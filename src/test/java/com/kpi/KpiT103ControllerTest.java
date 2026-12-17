package com.kpi;

import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class KpiT103ControllerTest {

    private KpiT103Controller.MajorRow major(String campus, String facultyGroup, String code, String name, int init, int fin, int elig, int grad) {
        KpiT103Controller.MajorRow m = new KpiT103Controller.MajorRow();
        m.campus = campus;
        m.facultyGroup = facultyGroup;
        m.majorCode = code;
        m.majorName = name;
        m.initialStudents = init;
        m.finalStudents = fin;
        m.eligibleStudents = elig;
        m.graduatedStudents = grad;
        m.rateByFinal = fin > 0 ? KpiT103Controller.round2(grad * 100.0 / fin) : 0.0;
        m.rateByInitial = init > 0 ? KpiT103Controller.round2(grad * 100.0 / init) : 0.0;
        return m;
    }

    @Test
    void normalizeBatchCodeMapsAliasesCorrectly() {
        assertEquals("DOT_1", KpiT103Controller.normalizeBatchCode(null));
        assertEquals("DOT_1", KpiT103Controller.normalizeBatchCode(""));
        assertEquals("DOT_1", KpiT103Controller.normalizeBatchCode("DOT_1"));
        assertEquals("DOT_1", KpiT103Controller.normalizeBatchCode("spring"));
        assertEquals("DOT_2", KpiT103Controller.normalizeBatchCode("DOT_2"));
        assertEquals("DOT_2", KpiT103Controller.normalizeBatchCode("2"));
        assertEquals("DOT_2", KpiT103Controller.normalizeBatchCode("fall"));
        assertEquals("DOT_2", KpiT103Controller.normalizeBatchCode("october"));
    }

    @Test
    void classifyFacultyGroupSeparatesTechnicalAndEconomicsUndergradPrograms() {
        assertEquals("KY_THUAT", KpiT103Controller.classifyFacultyGroup("7480201", "Ngành Công nghệ thông tin"));
        assertEquals("KY_THUAT", KpiT103Controller.classifyFacultyGroup("7520207", "Ngành Kỹ thuật Điện tử viễn thông"));
        assertEquals("KY_THUAT", KpiT103Controller.classifyFacultyGroup("7329001", "Ngành Công nghệ đa phương tiện"));
        assertEquals("KINH_TE", KpiT103Controller.classifyFacultyGroup("7320104", "Ngành Truyền thông đa phương tiện"));
        assertEquals("KINH_TE", KpiT103Controller.classifyFacultyGroup("7340101", "Ngành Quản trị kinh doanh"));
        assertEquals("KINH_TE", KpiT103Controller.classifyFacultyGroup("7340301", "Ngành Kế toán"));
    }

    @Test
    void dynamicTemplateHasTwoCampusSheetsNoPercentColumnsAndParsesRoundTrip() throws Exception {
        List<KpiT103Controller.ProgramItem> programs = Arrays.asList(
            new KpiT103Controller.ProgramItem("7480201", "Ngành Công nghệ thông tin", "KY_THUAT"),
            new KpiT103Controller.ProgramItem("7480201", "Chương trình Công nghệ thông tin hệ CLC", "KY_THUAT"),
            new KpiT103Controller.ProgramItem("7340101", "Ngành Quản trị kinh doanh", "KINH_TE"),
            new KpiT103Controller.ProgramItem("7340115", "Ngành Marketing", "KINH_TE")
        );

        byte[] bytes = KpiT103Controller.buildDynamicTemplateWorkbook(programs);
        assertTrue(bytes.length > 0);

        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            assertEquals(3, wb.getNumberOfSheets());
            Sheet hn = wb.getSheet("HN");
            Sheet hcm = wb.getSheet("HCM");
            Sheet guide = wb.getSheet("Huongdan");
            assertNotNull(hn);
            assertNotNull(hcm);
            assertNotNull(guide);

            // Verify header row (row 4 / index 3) has 8 columns, NO Ghi chú, NO parenthetical notes, NO percentage columns
            Row header = hn.getRow(3);
            assertNotNull(header);
            assertEquals(8, header.getLastCellNum());
            assertEquals("Số SV đầu khóa", header.getCell(4).getStringCellValue());
            assertEquals("Số SV cuối khóa", header.getCell(5).getStringCellValue());
            for (int c = 0; c < header.getLastCellNum(); c++) {
                String h = header.getCell(c).getStringCellValue();
                assertFalse(h.contains("%") || h.toLowerCase().contains("tỷ lệ"),
                    "Template should ask for numbers only, found header: " + h);
                assertFalse(h.toLowerCase().contains("ghi chú"),
                    "Template should not have Ghi chú column, found: " + h);
            }

            // Fill numeric counts ONLY (no formulas, no percentages) on HN sheet starting at Row 5 (index 4)
            // Row 5 (idx 4): 7480201 Ngành CNTT
            hn.getRow(4).getCell(4).setCellValue(806);
            hn.getRow(4).getCell(5).setCellValue(730);
            hn.getRow(4).getCell(6).setCellValue(454);
            hn.getRow(4).getCell(7).setCellValue(454);

            // Row 6 (idx 5): 7480201 CNTT hệ CLC (same 7-digit code, different track name!)
            hn.getRow(5).getCell(4).setCellValue(200);
            hn.getRow(5).getCell(5).setCellValue(184);
            hn.getRow(5).getCell(6).setCellValue(114);
            hn.getRow(5).getCell(7).setCellValue(114);

            // Row 7 (idx 6): 7340101 QTKD left blank -> should be skipped
            // Row 8 (idx 7): 7340115 Marketing
            hn.getRow(7).getCell(4).setCellValue(300);
            hn.getRow(7).getCell(5).setCellValue(280);
            hn.getRow(7).getCell(6).setCellValue(240);
            hn.getRow(7).getCell(7).setCellValue(238);

            // Append a custom brand-new major row at bottom + a manual "Tổng cộng" row that must be ignored
            Row customRow = hn.getRow(8);
            customRow.getCell(1).setCellValue("7480199");
            customRow.getCell(2).setCellValue("Ngành mới thử nghiệm");
            customRow.getCell(3).setCellValue("Khối Kỹ thuật");
            customRow.getCell(4).setCellValue(50);
            customRow.getCell(5).setCellValue(46);
            customRow.getCell(6).setCellValue(40);
            customRow.getCell(7).setCellValue(40);

            Row footerRow = hn.createRow(12);
            footerRow.createCell(2).setCellValue("Tổng cộng");
            footerRow.createCell(4).setCellValue(9999);
            footerRow.createCell(5).setCellValue(9999);
            footerRow.createCell(6).setCellValue(9999);
            footerRow.createCell(7).setCellValue(9999);

            FormulaEvaluator eval = wb.getCreationHelper().createFormulaEvaluator();
            KpiT103Controller.SheetData parsed = KpiT103Controller.parseSheet(hn, eval, "HN");

            // 4 non-zero rows (QTKD blank skipped, Tổng cộng footer ignored)
            assertEquals(4, parsed.majors.size());

            // Technical = 730 + 184 + 46 = 960 final, 454 + 114 + 40 = 608 graduated -> 63.33%
            assertEquals(1056, parsed.technical.initialStudents);
            assertEquals(960, parsed.technical.finalStudents);
            assertEquals(608, parsed.technical.graduatedStudents);
            assertEquals(63.33, parsed.technical.rateByFinal, 0.001);

            // Economics = 280 final, 238 graduated -> 85.00%
            assertEquals(300, parsed.economics.initialStudents);
            assertEquals(280, parsed.economics.finalStudents);
            assertEquals(238, parsed.economics.graduatedStudents);
            assertEquals(85.0, parsed.economics.rateByFinal, 0.001);
        }
    }

    @Test
    void combineDisjointBatchesTechnicalInDot1AndEconomicsInDot2() {
        KpiT103Controller.BatchSnapshot dot1 = new KpiT103Controller.BatchSnapshot("DOT_1");
        dot1.cohort = "Khóa 2021";
        dot1.milestone = "T5.2026";
        dot1.hnTechnical = new KpiT103Controller.FacultyGroupStats(2022, 1924, 1159, 1159);
        dot1.hcmTechnical = new KpiT103Controller.FacultyGroupStats(565, 473, 199, 199);

        KpiT103Controller.BatchSnapshot dot2 = new KpiT103Controller.BatchSnapshot("DOT_2");
        dot2.cohort = "Khóa 2022";
        dot2.milestone = "T10.2026";
        dot2.hnEconomics = new KpiT103Controller.FacultyGroupStats(931, 895, 747, 747);
        dot2.hcmEconomics = new KpiT103Controller.FacultyGroupStats(166, 158, 113, 113);

        KpiT103Controller.CombinedResult combined = KpiT103Controller.combineBatches(Arrays.asList(dot1, dot2));

        assertEquals(2397, combined.allTechnical.finalStudents);
        assertEquals(1358, combined.allTechnical.graduatedStudents);
        assertEquals(1053, combined.allEconomics.finalStudents);
        assertEquals(860, combined.allEconomics.graduatedStudents);
        assertEquals(3450, combined.allTotal.finalStudents);
        assertEquals(2218, combined.allTotal.graduatedStudents);
        assertEquals(64.29, combined.allTotal.rateByFinal, 0.001);
        assertTrue(combined.warnings.isEmpty());
    }

    @Test
    void combineKeepsSameCodeTracksDistinctAndMergesMakeupStudentsCleanly() {
        KpiT103Controller.BatchSnapshot dot1 = new KpiT103Controller.BatchSnapshot("DOT_1");
        dot1.cohort = "Khóa 2021";
        dot1.milestone = "T5.2026";
        dot1.hnTechnical = new KpiT103Controller.FacultyGroupStats(1006, 914, 568, 568);
        dot1.majors.add(major("HN", "KY_THUAT", "7480201", "Ngành Công nghệ thông tin", 806, 730, 454, 454));
        dot1.majors.add(major("HN", "KY_THUAT", "7480201", "Chương trình Công nghệ thông tin hệ CLC", 200, 184, 114, 114));

        KpiT103Controller.BatchSnapshot dot2 = new KpiT103Controller.BatchSnapshot("DOT_2");
        dot2.cohort = "Khóa 2021";
        dot2.milestone = "T10.2026";
        // Economics rows + 35 make-up students for 7480201 Ngành CNTT (baseline repeated to test no double-counting)
        dot2.hnTechnical = new KpiT103Controller.FacultyGroupStats(806, 730, 40, 35);
        dot2.majors.add(major("HN", "KY_THUAT", "7480201", "Ngành Công nghệ thông tin", 806, 730, 40, 35));
        dot2.hnEconomics = new KpiT103Controller.FacultyGroupStats(931, 895, 747, 747);
        dot2.majors.add(major("HN", "KINH_TE", "7340101", "Ngành Quản trị kinh doanh", 931, 895, 747, 747));

        KpiT103Controller.CombinedResult combined = KpiT103Controller.combineBatches(Arrays.asList(dot1, dot2));

        // 3 distinct rows: CNTT (merged), CNTT CLC (kept separate), QTKD
        assertEquals(3, combined.majors.size());
        assertEquals(914, combined.hnTechnical.finalStudents);
        assertEquals(603, combined.hnTechnical.graduatedStudents);
        assertEquals(895, combined.hnEconomics.finalStudents);
        assertEquals(747, combined.hnEconomics.graduatedStudents);
        assertEquals(1809, combined.allTotal.finalStudents);
        assertEquals(1350, combined.allTotal.graduatedStudents);
        assertTrue(combined.warnings.isEmpty());
    }

    @Test
    void combineEmitsWarningIfGraduatedExceedsFinalStudents() {
        KpiT103Controller.BatchSnapshot dot1 = new KpiT103Controller.BatchSnapshot("DOT_1");
        dot1.hnTechnical = new KpiT103Controller.FacultyGroupStats(806, 730, 454, 454);
        dot1.majors.add(major("HN", "KY_THUAT", "7480201", "Ngành Công nghệ thông tin", 806, 730, 454, 454));

        KpiT103Controller.BatchSnapshot dot2 = new KpiT103Controller.BatchSnapshot("DOT_2");
        dot2.hnTechnical = new KpiT103Controller.FacultyGroupStats(806, 730, 489, 489);
        dot2.majors.add(major("HN", "KY_THUAT", "7480201", "Ngành Công nghệ thông tin", 806, 730, 489, 489));

        KpiT103Controller.CombinedResult combined = KpiT103Controller.combineBatches(Arrays.asList(dot1, dot2));

        assertFalse(combined.warnings.isEmpty(), "Should warn when combined graduates exceed final cohort size");
        assertTrue(combined.warnings.stream().anyMatch(w -> w.contains("7480201")));
    }

    @Test
    void legacyHorizontalSheetStillParsesCleanly() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            Sheet hn = wb.createSheet("HN");
            hn.createRow(0).createCell(0).setCellValue("BÁO CÁO TỐT NGHIỆP KHÓA 2021");
            Row r3 = hn.createRow(2);
            r3.createCell(14).setCellValue("Tổng xét tốt nghiệp khối kỹ thuật");
            r3.createCell(16).setCellValue("Khối kinh tế và truyền thông đã tốt nghiệp");
            Row r4 = hn.createRow(3);
            r4.createCell(2).setCellValue("CNTT");
            Row r6 = hn.createRow(5);
            r6.createCell(2).setCellValue(806);
            r6.createCell(14).setCellValue(806);
            r6.createCell(16).setCellValue(931);
            Row r7 = hn.createRow(6);
            r7.createCell(2).setCellValue(730);
            r7.createCell(14).setCellValue(730);
            r7.createCell(16).setCellValue(895);
            Row r8 = hn.createRow(7);
            r8.createCell(2).setCellValue(454);
            r8.createCell(14).setCellValue(454);
            r8.createCell(16).setCellValue(747);
            Row r9 = hn.createRow(8);
            r9.createCell(1).setCellValue("Sinh viên tốt nghiệp 2021 (T3.2026)");
            r9.createCell(2).setCellValue(454);
            r9.createCell(14).setCellValue(454);
            r9.createCell(16).setCellValue(747);

            FormulaEvaluator eval = wb.getCreationHelper().createFormulaEvaluator();
            KpiT103Controller.SheetData parsed = KpiT103Controller.parseSheet(hn, eval, "HN");

            assertEquals("Khóa 2021", parsed.detectedCohort);
            assertEquals("T3.2026", parsed.detectedMilestone);
            assertEquals(730, parsed.technical.finalStudents);
            assertEquals(454, parsed.technical.graduatedStudents);
            assertEquals(895, parsed.economics.finalStudents);
            assertEquals(747, parsed.economics.graduatedStudents);
            assertEquals(1, parsed.majors.size());
        }
    }

    @Test
    void singleBatchPreservesExactTotals() {
        KpiT103Controller.BatchSnapshot dot1 = new KpiT103Controller.BatchSnapshot("DOT_1");
        dot1.batchLabel = KpiT103Controller.LABEL_DOT_1;
        dot1.fileName = "mau_t103.xlsx";
        dot1.hnTechnical = new KpiT103Controller.FacultyGroupStats(2022, 1924, 1159, 1159);
        dot1.hnEconomics = new KpiT103Controller.FacultyGroupStats(931, 895, 747, 747);

        KpiT103Controller.CombinedResult combined = KpiT103Controller.combineBatches(Collections.singletonList(dot1));

        assertEquals(2819, combined.allTotal.finalStudents);
        assertEquals(1906, combined.allTotal.graduatedStudents);
        assertEquals(67.61, combined.allTotal.rateByFinal, 0.001);
        assertTrue(combined.calcNote.contains("mau_t103.xlsx"));
        assertTrue(combined.warnings.isEmpty());
    }
}
