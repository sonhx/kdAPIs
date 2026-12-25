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
class KpiH401H407ControllerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private kpiExtend kpiExtendService;

    @InjectMocks
    private KpiH401Controller h401Controller;

    @InjectMocks
    private KpiH407Controller h407Controller;

    private MockMvc h401MockMvc;
    private MockMvc h407MockMvc;

    @BeforeEach
    void setup() {
        h401MockMvc = MockMvcBuilders.standaloneSetup(h401Controller).build();
        h407MockMvc = MockMvcBuilders.standaloneSetup(h407Controller).build();
    }

    @Test
    void h401TemplateContainsCombinedSheetAndHuongDan() throws Exception {
        MvcResult res = h401MockMvc.perform(get("/kpi/h401/template"))
                .andExpect(status().isOk())
                .andReturn();

        byte[] bytes = res.getResponse().getContentAsByteArray();
        assertTrue(bytes.length > 0);
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("H4.01_H4.06 - Tu van & CLB", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));
        }
    }

    @Test
    void h401UploadParsesCombinedSheetAndReturnsRates() throws Exception {
        byte[] templateBytes = h401MockMvc.perform(get("/kpi/h406/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] filledBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheet("H4.01_H4.06 - Tu van & CLB");
            Row row = sheet.getRow(4); // row 5 (1-indexed): HK1 2026-2027
            row.getCell(1).setCellValue("HK1");
            row.getCell(2).setCellValue("2025-2026");
            row.getCell(3).setCellValue(10000); // total students
            row.getCell(4).setCellValue(4500);  // advising students -> 45.00%
            row.getCell(5).setCellValue(2800);  // club students -> 28.00%
            wb.write(out);
            filledBytes = out.toByteArray();
        }

        Map<String, Object> dbRow = new LinkedHashMap<>();
        dbRow.put("id", 1L);
        dbRow.put("period_code", "TERM_2025-2026_HK1");
        dbRow.put("semester", "HK1");
        dbRow.put("school_year", "2025-2026");
        dbRow.put("row_order", 3);
        dbRow.put("total_students", 10000);
        dbRow.put("advising_students", 4500);
        dbRow.put("advising_rate", 45.00);
        dbRow.put("club_students", 2800);
        dbRow.put("club_rate", 28.00);
        dbRow.put("source_mode", "EXCEL_UPLOAD");
        dbRow.put("validation_status", "OK");
        dbRow.put("notes", "");
        dbRow.put("file_name", "mau_h401_h406_tu_van_clb_sv.xlsx");
        dbRow.put("batch_id", "batch-1");
        dbRow.put("uploaded_at", "2026-12-01T11:25:00");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_h401_h406_student_support WHERE period_code = ?"), anyString()))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_h401_h406_student_support ORDER BY")))
                .thenReturn(List.of(dbRow));

        MockMultipartFile file = new MockMultipartFile(
                "file",
                "mau_h401_h406_tu_van_clb_sv.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                filledBytes
        );

        h401MockMvc.perform(multipart("/kpi/h401/upload")
                        .file(file)
                        .param("period", "TERM_2025-2026_HK1")
                        .param("kpi_code", "H4.06"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.uploaded_count").value(1))
                .andExpect(jsonPath("$.active_h401_rate").value(45.0))
                .andExpect(jsonPath("$.active_h406_rate").value(28.0))
                .andExpect(jsonPath("$.active_rate").value(28.0));

        verify(kpiExtendService, atLeastOnce()).invalidateKpisWithAssignmentsCache();
    }

    @Test
    void h401AndH406SeparateTemplatesAndUploadWorkIndependently() throws Exception {
        byte[] h401Bytes = h401MockMvc.perform(get("/kpi/h401/template/separate"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(h401Bytes))) {
            assertEquals("H4.01 - Tu van hoc tap", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));
        }

        byte[] h406Bytes = h401MockMvc.perform(get("/kpi/h406/template/separate"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] filledH406Bytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(h406Bytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            assertEquals("H4.06 - CLB SV", wb.getSheetName(0));
            Sheet sheet = wb.getSheetAt(0);
            Row row = sheet.getRow(4); // row 5 (1-indexed): HK1 2026-2027
            row.getCell(3).setCellValue(10000); // total students
            row.getCell(4).setCellValue(3500);  // club students -> 35.00%
            wb.write(out);
            filledH406Bytes = out.toByteArray();
        }

        Map<String, Object> dbRow = new LinkedHashMap<>();
        dbRow.put("id", 2L);
        dbRow.put("period_code", "TERM_2026-2027_HK1");
        dbRow.put("semester", "HK1");
        dbRow.put("school_year", "2026-2027");
        dbRow.put("row_order", 1);
        dbRow.put("total_students", 10000);
        dbRow.put("advising_students", 5000);
        dbRow.put("advising_rate", 50.00);
        dbRow.put("club_students", 3500);
        dbRow.put("club_rate", 35.00);
        dbRow.put("source_mode", "EXCEL_UPLOAD");
        dbRow.put("validation_status", "OK");
        dbRow.put("notes", "");
        dbRow.put("file_name", "mau_h406_clb_hoc_thuat_ky_nang.xlsx");
        dbRow.put("batch_id", "batch-h406-sep");
        dbRow.put("uploaded_at", "2026-12-23T10:00:00");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_h401_h406_student_support WHERE period_code = ?"), anyString()))
                .thenReturn(List.of(dbRow));
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_h401_h406_student_support ORDER BY")))
                .thenReturn(List.of(dbRow));

        MockMultipartFile h406File = new MockMultipartFile(
                "file",
                "mau_h406_clb_hoc_thuat_ky_nang.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                filledH406Bytes
        );

        h401MockMvc.perform(multipart("/kpi/h406/upload")
                        .file(h406File)
                        .param("period", "TERM_2026-2027_HK1")
                        .param("kpi_code", "H4.06")
                        .param("separate", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_h406_rate").value(35.0))
                .andExpect(jsonPath("$.active_rate").value(35.0));

        // Verify H4.01 was NOT synced to kpi_data_points when uploading H4.06 in separate mode
        verify(jdbcTemplate, never()).queryForObject(
                contains("FROM dbo.kpi_definitions WHERE kpi_code = ?"),
                eq(Integer.class),
                eq("H4.01")
        );

        // Uploading an H4.01 template under H4.06 separate mode should fail validation cleanly
        MockMultipartFile wrongFile = new MockMultipartFile(
                "file",
                "mau_h401_tu_van_hoc_tap.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                h401Bytes
        );
        h401MockMvc.perform(multipart("/kpi/h406/upload")
                        .file(wrongFile)
                        .param("period", "TERM_2026-2027_HK1")
                        .param("kpi_code", "H4.06")
                        .param("separate", "true"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));
    }

    @Test
    void h401SaveManualRejectsInvalidNumerator() throws Exception {
        String badJson = "{\"period\":\"TERM_2025-2026_HK1\",\"kpi_code\":\"H4.01\",\"total_students\":1000,\"advising_students\":1200}";
        h401MockMvc.perform(post("/kpi/h401/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(badJson))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));
    }

    @Test
    void h407TemplateAndManualSaveWorkForSchoolYear() throws Exception {
        MvcResult res = h407MockMvc.perform(get("/kpi/h407/template"))
                .andExpect(status().isOk())
                .andReturn();

        byte[] bytes = res.getResponse().getContentAsByteArray();
        assertTrue(bytes.length > 0);
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("H4.07 - Hoat dong cong dong", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));
        }

        Map<String, Object> dbRow = new LinkedHashMap<>();
        dbRow.put("id", 1L);
        dbRow.put("period_code", "SCHOOLYEAR_2025-2026");
        dbRow.put("school_year", "2025-2026");
        dbRow.put("row_order", 1);
        dbRow.put("total_students", 12000);
        dbRow.put("community_students", 9600);
        dbRow.put("community_rate", 80.00);
        dbRow.put("source_mode", "MANUAL_SUMMARY");
        dbRow.put("validation_status", "OK");
        dbRow.put("notes", "");
        dbRow.put("file_name", "Nhập trực tiếp trên hệ thống");
        dbRow.put("batch_id", "batch-h407");
        dbRow.put("uploaded_at", "2026-12-01T11:25:00");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_h407_community_activities WHERE period_code = ?"), anyString()))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_h407_community_activities ORDER BY")))
                .thenReturn(List.of(dbRow));

        String json = "{\"period\":\"SCHOOLYEAR_2025-2026\",\"total_students\":12000,\"community_students\":9600}";
        h407MockMvc.perform(post("/kpi/h407/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_period_code").value("SCHOOLYEAR_2025-2026"))
                .andExpect(jsonPath("$.active_rate").value(80.0));
    }
}
