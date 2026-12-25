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
class KpiG203ControllerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private kpiExtend kpiExtendService;

    @InjectMocks
    private KpiG203Controller g203Controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(g203Controller).build();
    }

    @Test
    void g203TemplateContainsExpectedSheets() throws Exception {
        MvcResult res = mockMvc.perform(get("/kpi/g203/template"))
                .andExpect(status().isOk())
                .andReturn();

        byte[] bytes = res.getResponse().getContentAsByteArray();
        assertTrue(bytes.length > 0);
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("G2.03 - Tap huan QA OBE", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));
        }
    }

    @Test
    void g203UploadParsesExcelAndReturnsRate() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/g203/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] filledBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheet("G2.03 - Tap huan QA OBE");
            Row row = sheet.getRow(4); // Single cycle row
            row.getCell(1).setCellValue("2025-2026");
            row.getCell(2).setCellValue(360); // trained lecturers
            row.getCell(3).setCellValue(450); // total lecturers -> 80.00%
            wb.write(out);
            filledBytes = out.toByteArray();
        }

        Map<String, Object> dbRow = new LinkedHashMap<>();
        dbRow.put("id", 1L);
        dbRow.put("period_code", "SCHOOLYEAR_2025-2026");
        dbRow.put("school_year", "2025-2026");
        dbRow.put("row_order", 4);
        dbRow.put("total_lecturers", 450);
        dbRow.put("trained_lecturers", 360);
        dbRow.put("trained_rate", 80.00);
        dbRow.put("source_mode", "EXCEL_UPLOAD");
        dbRow.put("validation_status", "OK");
        dbRow.put("notes", "");
        dbRow.put("file_name", "mau_g203_tap_huan_qa_obe_gv.xlsx");
        dbRow.put("batch_id", "batch-g203");
        dbRow.put("uploaded_at", "2026-12-01T11:50:00");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_g203_qa_obe_training WHERE period_code = ?"), anyString()))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_g203_qa_obe_training ORDER BY")))
                .thenReturn(List.of(dbRow));

        MockMultipartFile file = new MockMultipartFile(
                "file",
                "mau_g203_tap_huan_qa_obe_gv.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                filledBytes
        );

        mockMvc.perform(multipart("/kpi/g203/upload")
                        .file(file)
                        .param("period", "SCHOOLYEAR_2025-2026"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.uploaded_count").value(1))
                .andExpect(jsonPath("$.active_period_code").value("SCHOOLYEAR_2025-2026"))
                .andExpect(jsonPath("$.active_rate").value(80.0));

        verify(kpiExtendService, atLeastOnce()).invalidateKpisWithAssignmentsCache();
    }

    @Test
    void g203ManualSaveWorksAndRejectsInvalidNumerator() throws Exception {
        String badJson = "{\"period\":\"SCHOOLYEAR_2025-2026\",\"total_lecturers\":400,\"trained_lecturers\":450}";
        mockMvc.perform(post("/kpi/g203/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(badJson))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        Map<String, Object> dbRow = new LinkedHashMap<>();
        dbRow.put("id", 1L);
        dbRow.put("period_code", "SCHOOLYEAR_2025-2026");
        dbRow.put("school_year", "2025-2026");
        dbRow.put("row_order", 1);
        dbRow.put("total_lecturers", 500);
        dbRow.put("trained_lecturers", 425);
        dbRow.put("trained_rate", 85.00);
        dbRow.put("source_mode", "MANUAL_SUMMARY");
        dbRow.put("validation_status", "OK");
        dbRow.put("notes", "");
        dbRow.put("file_name", "Nhập trực tiếp trên hệ thống");
        dbRow.put("batch_id", "batch-g203-manual");
        dbRow.put("uploaded_at", "2026-12-01T11:50:00");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_g203_qa_obe_training WHERE period_code = ?"), anyString()))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_g203_qa_obe_training ORDER BY")))
                .thenReturn(List.of(dbRow));

        String goodJson = "{\"period\":\"SCHOOLYEAR_2025-2026\",\"total_lecturers\":500,\"trained_lecturers\":425}";
        mockMvc.perform(post("/kpi/g203/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(goodJson))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_period_code").value("SCHOOLYEAR_2025-2026"))
                .andExpect(jsonPath("$.active_rate").value(85.0));
    }
}
