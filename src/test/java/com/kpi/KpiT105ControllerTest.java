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
class KpiT105ControllerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private kpiExtend kpiExtendService;

    @InjectMocks
    private KpiT105Controller t105Controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(t105Controller).build();
    }

    @Test
    void t105TemplateContainsExpectedSheets() throws Exception {
        MvcResult res = mockMvc.perform(get("/kpi/t105/template"))
                .andExpect(status().isOk())
                .andReturn();

        byte[] bytes = res.getResponse().getContentAsByteArray();
        assertTrue(bytes.length > 0);
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertTrue(wb.getSheetName(0).contains("T1.05"));
            Row headerRow = wb.getSheetAt(0).getRow(3);
            assertNotNull(headerRow);
            assertEquals(5, headerRow.getLastCellNum());
            assertTrue(headerRow.getCell(4).getStringCellValue().contains("T1.05"));
            assertNull(headerRow.getCell(5));
        }
    }

    @Test
    void t105UploadParsesExcelAndReturnsDropoutRate() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/t105/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] filledBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheetAt(0);
            Row row = sheet.getRow(7); // 2025-2026
            if (row.getCell(2) == null) row.createCell(2);
            if (row.getCell(3) == null) row.createCell(3);
            row.getCell(2).setCellValue(450);   // dropout / suspended
            row.getCell(3).setCellValue(15000); // initial -> 3.00%
            wb.write(out);
            filledBytes = out.toByteArray();
        }

        Map<String, Object> dbRow = new LinkedHashMap<>();
        dbRow.put("id", 1L);
        dbRow.put("period_code", "SCHOOLYEAR_2025-2026");
        dbRow.put("school_year", "2025-2026");
        dbRow.put("row_order", 4);
        dbRow.put("initial_students", 15000);
        dbRow.put("dropout_suspended_students", 450);
        dbRow.put("dropout_rate", 3.00);
        dbRow.put("source_mode", "EXCEL_UPLOAD");
        dbRow.put("validation_status", "OK");
        dbRow.put("notes", "");
        dbRow.put("file_name", "mau_t105_sv_thoi_hoc_bao_luu.xlsx");
        dbRow.put("batch_id", "batch-t105");
        dbRow.put("uploaded_at", "2026-12-16T17:50:00");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_t105_dropout_data WHERE period_code = ?"), anyString()))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_t105_dropout_data ORDER BY")))
                .thenReturn(List.of(dbRow));

        MockMultipartFile file = new MockMultipartFile(
                "file",
                "mau_t105_sv_thoi_hoc_bao_luu.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                filledBytes
        );

        mockMvc.perform(multipart("/kpi/t105/upload")
                        .file(file)
                        .param("period", "SCHOOLYEAR_2025-2026"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.kpi_code").value("T1.05"))
                .andExpect(jsonPath("$.active_rate").value(3.0));

        verify(kpiExtendService, atLeastOnce()).invalidateKpisWithAssignmentsCache();
    }

    @Test
    void t105SaveManualRejectsInvalidInput() throws Exception {
        mockMvc.perform(post("/kpi/t105/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"SCHOOLYEAR_2025-2026\",\"dropout_suspended_students\":500,\"initial_students\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));
    }
}
