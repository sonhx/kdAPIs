package com.kpi;

import org.apache.poi.ss.usermodel.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class KpiC505ControllerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @InjectMocks
    private KpiC505Controller controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void templateHasSplitSchoolYearAndTermColumnsWithoutSttOrNote() throws Exception {
        MvcResult res = mockMvc.perform(get("/kpi/c505/template"))
                .andExpect(status().isOk())
                .andReturn();

        byte[] bytes = res.getResponse().getContentAsByteArray();
        assertTrue(bytes.length > 0);
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("C5.05 - Hai long phan hoi", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));

            Sheet ws = wb.getSheetAt(0);
            Row hdr = ws.getRow(3);
            assertNotNull(hdr);
            assertEquals(3, hdr.getLastCellNum());
            assertEquals("Năm học", hdr.getCell(0).getStringCellValue());
            assertEquals("Học kỳ", hdr.getCell(1).getStringCellValue());
            assertEquals("Điểm trung bình (1–5)", hdr.getCell(2).getStringCellValue());

            assertNull(ws.getRow(5));
            assertNull(ws.getRow(6));

            boolean hasSchoolYearValidation = ws.getDataValidations().stream().anyMatch(dv ->
                    dv.getValidationConstraint().getValidationType() == DataValidationConstraint.ValidationType.FORMULA
                            && dv.getRegions().getCellRangeAddress(0).getFirstColumn() == 0
                            && dv.getRegions().getCellRangeAddress(0).getFirstRow() == 4
                            && dv.getValidationConstraint().getFormula1().contains("LEN(A5)=9")
            );
            assertTrue(hasSchoolYearValidation, "Template must enforce yyyy-yyyy custom DataValidation on A5");

            boolean hasTermDropdown = ws.getDataValidations().stream().anyMatch(dv ->
                    dv.getValidationConstraint().getValidationType() == DataValidationConstraint.ValidationType.LIST
                            && dv.getRegions().getCellRangeAddress(0).getFirstColumn() == 1
                            && dv.getRegions().getCellRangeAddress(0).getFirstRow() == 4
            );
            assertTrue(hasTermDropdown, "Template must include HK1/HK2/HK3 dropdown on B5");
        }
    }

    @Test
    void uploadParsesSplitSchoolYearAndTermColumns() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/c505/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] filledBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet ws = wb.getSheetAt(0);
            Row row = ws.getRow(4);
            (row.getCell(0) != null ? row.getCell(0) : row.createCell(0)).setCellValue("2025-2026");
            (row.getCell(1) != null ? row.getCell(1) : row.createCell(1)).setCellValue("HK2");
            (row.getCell(2) != null ? row.getCell(2) : row.createCell(2)).setCellValue(4.35);
            wb.write(out);
            filledBytes = out.toByteArray();
        }

        Map<String, Object> dbRow = new LinkedHashMap<>();
        dbRow.put("id", 1L);
        dbRow.put("period_code", "TERM_2025-2026_HK2");
        dbRow.put("report_period_label", "HK2 2025-2026");
        dbRow.put("row_order", 1);
        dbRow.put("average_score", 4.35);
        dbRow.put("source_mode", "EXCEL_UPLOAD");
        dbRow.put("validation_status", "OK");
        dbRow.put("notes", "");
        dbRow.put("file_name", "mau_c505_hai_long_phan_hoi_cai_tien.xlsx");
        dbRow.put("batch_id", "batch-c505");
        dbRow.put("uploaded_at", "2026-12-25T14:10:00");

        when(jdbcTemplate.queryForList(contains("SELECT id, period_code FROM dbo.kpi_c505_feedback_summary")))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_c505_feedback_summary ORDER BY")))
                .thenReturn(List.of(dbRow));

        MockMultipartFile file = new MockMultipartFile(
                "file",
                "mau_c505_hai_long_phan_hoi_cai_tien.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                filledBytes
        );

        mockMvc.perform(multipart("/kpi/c505/upload")
                        .file(file)
                        .param("period", "TERM_2025-2026_HK2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_period").value("TERM_2025-2026_HK2"))
                .andExpect(jsonPath("$.active_value").value(4.35));
    }

    @Test
    void uploadRejectsInvalidSchoolYearFormat() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/c505/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        for (String badYear : List.of("2026", "2025/2026", "2025-2028")) {
            byte[] filledBytes;
            try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                Sheet ws = wb.getSheetAt(0);
                Row row = ws.getRow(4);
                (row.getCell(0) != null ? row.getCell(0) : row.createCell(0)).setCellValue(badYear);
                (row.getCell(1) != null ? row.getCell(1) : row.createCell(1)).setCellValue("HK2");
                (row.getCell(2) != null ? row.getCell(2) : row.createCell(2)).setCellValue(4.20);
                wb.write(out);
                filledBytes = out.toByteArray();
            }

            MockMultipartFile file = new MockMultipartFile(
                    "file",
                    "mau_c505_hai_long_phan_hoi_cai_tien.xlsx",
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                    filledBytes
            );

            mockMvc.perform(multipart("/kpi/c505/upload")
                            .file(file)
                            .param("period", "TERM_2025-2026_HK2"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.status").value("ERROR"))
                    .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("yyyy-yyyy")));
        }
    }
}
