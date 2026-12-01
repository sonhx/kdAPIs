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
            assertEquals("Huong dan", wb.getSheetName(1));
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
            Row row = sheet.getRow(6); // HK1 2025-2026
            row.getCell(3).setCellValue(10000); // total students
            row.getCell(4).setCellValue(4500);  // advising students -> 45.00%
            row.getCell(6).setCellValue(2800);  // club students -> 28.00%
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
            assertEquals("Huong dan", wb.getSheetName(1));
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
