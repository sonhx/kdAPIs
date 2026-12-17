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
class KpiQ701ControllerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private kpiExtend kpiExtendService;

    @InjectMocks
    private KpiQ701Controller q701Controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(q701Controller).build();
    }

    @Test
    void q701TemplateContainsExpectedSheets() throws Exception {
        MvcResult res = mockMvc.perform(get("/kpi/q701/template"))
                .andExpect(status().isOk())
                .andReturn();

        byte[] bytes = res.getResponse().getContentAsByteArray();
        assertTrue(bytes.length > 0);
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertTrue(wb.getSheetName(0).contains("Q7.01"));
        }
    }

    @Test
    void q701UploadParsesExcelAndReturnsRatio() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/q701/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] filledBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheetAt(0);
            Row row = sheet.getRow(4); // Single cycle row (Row 5)
            row.getCell(1).setCellValue("2025-2026");
            if (row.getCell(2) == null) row.createCell(2);
            if (row.getCell(3) == null) row.createCell(3);
            row.getCell(2).setCellValue(618);   // FTE GV
            row.getCell(3).setCellValue(18500); // FTE SV -> 0.0334
            wb.write(out);
            filledBytes = out.toByteArray();
        }

        Map<String, Object> dbRow = new LinkedHashMap<>();
        dbRow.put("id", 1L);
        dbRow.put("period_code", "SCHOOLYEAR_2025-2026");
        dbRow.put("school_year", "2025-2026");
        dbRow.put("row_order", 4);
        dbRow.put("fte_lecturers", 618.0);
        dbRow.put("fte_students", 18500.0);
        dbRow.put("fte_ratio", 0.0334);
        dbRow.put("students_per_lecturer", 29.94);
        dbRow.put("source_mode", "EXCEL_UPLOAD");
        dbRow.put("validation_status", "OK");
        dbRow.put("notes", "");
        dbRow.put("file_name", "mau_q701_gv_co_huu_sv_fte.xlsx");
        dbRow.put("batch_id", "batch-q701");
        dbRow.put("uploaded_at", "2026-12-16T17:15:00");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_q701_fte_ratio_summary WHERE period_code = ?"), anyString()))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_q701_fte_ratio_summary ORDER BY")))
                .thenReturn(List.of(dbRow));

        MockMultipartFile file = new MockMultipartFile(
                "file",
                "mau_q701_gv_co_huu_sv_fte.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                filledBytes
        );

        mockMvc.perform(multipart("/kpi/q701/upload")
                        .file(file)
                        .param("period", "SCHOOLYEAR_2025-2026"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.uploaded_count").value(1))
                .andExpect(jsonPath("$.active_period_code").value("SCHOOLYEAR_2025-2026"))
                .andExpect(jsonPath("$.active_rate").value(0.0334));

        verify(kpiExtendService, atLeastOnce()).invalidateKpisWithAssignmentsCache();
    }

    @Test
    void q701SaveManualRejectsInvalidInput() throws Exception {
        mockMvc.perform(post("/kpi/q701/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"SCHOOLYEAR_2025-2026\",\"fte_lecturers\":618,\"fte_students\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));
    }

    @Test
    void q701SaveManualPersistsValidRatio() throws Exception {
        Map<String, Object> dbRow = new LinkedHashMap<>();
        dbRow.put("id", 2L);
        dbRow.put("period_code", "SCHOOLYEAR_2025-2026");
        dbRow.put("school_year", "2025-2026");
        dbRow.put("row_order", 1);
        dbRow.put("fte_lecturers", 620.0);
        dbRow.put("fte_students", 18600.0);
        dbRow.put("fte_ratio", 0.0333);
        dbRow.put("students_per_lecturer", 30.0);
        dbRow.put("source_mode", "MANUAL_SUMMARY");
        dbRow.put("validation_status", "OK");
        dbRow.put("notes", "");
        dbRow.put("file_name", "Nhập trực tiếp trên hệ thống");
        dbRow.put("batch_id", "batch-manual");
        dbRow.put("uploaded_at", "2026-12-16T17:20:00");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_q701_fte_ratio_summary WHERE period_code = ?"), anyString()))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_q701_fte_ratio_summary ORDER BY")))
                .thenReturn(List.of(dbRow));

        mockMvc.perform(post("/kpi/q701/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"SCHOOLYEAR_2025-2026\",\"fte_lecturers\":620,\"fte_students\":18600}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_rate").value(0.0333));

        verify(kpiExtendService, atLeastOnce()).invalidateKpisWithAssignmentsCache();
    }
}
