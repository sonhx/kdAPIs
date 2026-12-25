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
class KpiQ706ControllerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private kpiExtend kpiExtendService;

    @InjectMocks
    private KpiQ706Controller q706Controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(q706Controller).build();
    }

    @Test
    void q706TemplateContainsExpectedSheets() throws Exception {
        MvcResult res = mockMvc.perform(get("/kpi/q706/template"))
                .andExpect(status().isOk())
                .andReturn();

        byte[] bytes = res.getResponse().getContentAsByteArray();
        assertTrue(bytes.length > 0);
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("Q7.06 - Hoan thanh nhiem vu", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));
        }
    }

    @Test
    void q706UploadParsesExcelAndReturnsRate() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/q706/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] filledBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheet("Q7.06 - Hoan thanh nhiem vu");
            Row row = sheet.getRow(4); // Single cycle row
            row.getCell(1).setCellValue("2025-2026");
            row.getCell(2).setCellValue(920); // completed employees
            row.getCell(3).setCellValue(1000); // total employees -> 92.00%
            wb.write(out);
            filledBytes = out.toByteArray();
        }

        Map<String, Object> dbRow = new LinkedHashMap<>();
        dbRow.put("id", 1L);
        dbRow.put("period_code", "SCHOOLYEAR_2025-2026");
        dbRow.put("school_year", "2025-2026");
        dbRow.put("row_order", 4);
        dbRow.put("completed_employees", 920);
        dbRow.put("total_employees", 1000);
        dbRow.put("completion_rate", 92.00);
        dbRow.put("source_mode", "EXCEL_UPLOAD");
        dbRow.put("validation_status", "OK");
        dbRow.put("notes", "");
        dbRow.put("file_name", "mau_q706_nhan_vien_hoan_thanh_nhiem_vu.xlsx");
        dbRow.put("batch_id", "batch-q706");
        dbRow.put("uploaded_at", "2026-12-02T15:30:00");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_q706_task_completion_summary WHERE period_code = ?"), anyString()))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_q706_task_completion_summary ORDER BY")))
                .thenReturn(List.of(dbRow));

        MockMultipartFile file = new MockMultipartFile(
                "file",
                "mau_q706_nhan_vien_hoan_thanh_nhiem_vu.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                filledBytes
        );

        mockMvc.perform(multipart("/kpi/q706/upload")
                        .file(file)
                        .param("period", "SCHOOLYEAR_2025-2026"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.uploaded_count").value(1))
                .andExpect(jsonPath("$.active_period_code").value("SCHOOLYEAR_2025-2026"))
                .andExpect(jsonPath("$.active_rate").value(92.0));

        verify(kpiExtendService, atLeastOnce()).invalidateKpisWithAssignmentsCache();
    }

    @Test
    void q706ManualSaveWorksAndRejectsInvalidNumerator() throws Exception {
        String badJson = "{\"period\":\"SCHOOLYEAR_2025-2026\",\"total_employees\":400,\"completed_employees\":450}";
        mockMvc.perform(post("/kpi/q706/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(badJson))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        Map<String, Object> dbRow = new LinkedHashMap<>();
        dbRow.put("id", 1L);
        dbRow.put("period_code", "SCHOOLYEAR_2025-2026");
        dbRow.put("school_year", "2025-2026");
        dbRow.put("row_order", 1);
        dbRow.put("completed_employees", 475);
        dbRow.put("total_employees", 500);
        dbRow.put("completion_rate", 95.00);
        dbRow.put("source_mode", "MANUAL_SUMMARY");
        dbRow.put("validation_status", "OK");
        dbRow.put("notes", "");
        dbRow.put("file_name", "Nhập trực tiếp trên hệ thống");
        dbRow.put("batch_id", "batch-q706-manual");
        dbRow.put("uploaded_at", "2026-12-02T15:30:00");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_q706_task_completion_summary WHERE period_code = ?"), anyString()))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_q706_task_completion_summary ORDER BY")))
                .thenReturn(List.of(dbRow));

        String goodJson = "{\"period\":\"SCHOOLYEAR_2025-2026\",\"total_employees\":500,\"completed_employees\":475}";
        mockMvc.perform(post("/kpi/q706/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(goodJson))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_period_code").value("SCHOOLYEAR_2025-2026"))
                .andExpect(jsonPath("$.active_rate").value(95.0));
    }
}
