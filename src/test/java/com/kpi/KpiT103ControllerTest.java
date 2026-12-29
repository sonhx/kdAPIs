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

            // Verify header row (row 4 / index 3) has 6 columns: TT, Mã ngành, Tên ngành, Khối ngành, Số SV tốt nghiệp đúng hạn, Tổng sinh viên khóa học
            Row header = hn.getRow(3);
            assertNotNull(header);
            assertEquals(6, header.getLastCellNum());
            assertEquals("TT", header.getCell(0).getStringCellValue());
            assertEquals("Mã ngành /\nCTĐT", header.getCell(1).getStringCellValue());
            assertEquals("Tên ngành / Chương trình đào tạo (Hệ Đại học)", header.getCell(2).getStringCellValue());
            assertEquals("Khối ngành", header.getCell(3).getStringCellValue());
            assertEquals("Số SV tốt nghiệp\nđúng hạn", header.getCell(4).getStringCellValue());
            assertEquals("Tổng sinh viên khóa học", header.getCell(5).getStringCellValue());
            for (int c = 0; c < header.getLastCellNum(); c++) {
                String h = header.getCell(c).getStringCellValue();
                assertFalse(h.contains("%") || h.toLowerCase().contains("tỷ lệ"),
                    "Template should ask for numbers only, found header: " + h);
                assertFalse(h.toLowerCase().contains("ghi chú"),
                    "Template should not have Ghi chú column, found: " + h);
                assertFalse(h.toLowerCase().contains("đầu khóa") || h.toLowerCase().contains("cuối khóa") || h.toLowerCase().contains("đủ đk"),
                    "Removed legacy column found: " + h);
            }

            // Verify both HN and HCM keep only 1 sample row (TT = 1) + 39 blank numbered rows (TT = 2..40)
            for (Sheet campusSheet : Arrays.asList(hn, hcm)) {
                Row sampleRow = campusSheet.getRow(4);
                assertNotNull(sampleRow);
                assertEquals(1, (int) sampleRow.getCell(0).getNumericCellValue());
                assertEquals("7480201", sampleRow.getCell(1).getStringCellValue());
                assertEquals("Ngành Công nghệ thông tin", sampleRow.getCell(2).getStringCellValue());
                assertEquals("Khối Kỹ thuật", sampleRow.getCell(3).getStringCellValue());
                assertEquals(CellType.BLANK, sampleRow.getCell(4).getCellType());
                assertEquals(CellType.BLANK, sampleRow.getCell(5).getCellType());

                for (int tt = 2; tt <= 40; tt++) {
                    Row blankRow = campusSheet.getRow(4 + tt - 1);
                    assertNotNull(blankRow, "Expected blank row for TT=" + tt);
                    assertEquals(tt, (int) blankRow.getCell(0).getNumericCellValue());
                    for (int c = 1; c <= 5; c++) {
                        assertEquals(CellType.BLANK, blankRow.getCell(c).getCellType(),
                            "Expected blank cell at sheet " + campusSheet.getSheetName() + " TT=" + tt + " col=" + c);
                    }
                }
            }

            // Verify Huongdan long wrapped lines have sufficient row height and wrapText enabled
            boolean checkedLongGuideRow = false;
            for (int r = 0; r <= guide.getLastRowNum(); r++) {
                Row gRow = guide.getRow(r);
                if (gRow == null || gRow.getCell(0) == null) continue;
                String txt = gRow.getCell(0).getStringCellValue();
                if (txt != null && txt.length() > 100) {
                    assertTrue(gRow.getHeightInPoints() > 30f,
                        "Long Huongdan row " + (r + 1) + " height too small: " + gRow.getHeightInPoints());
                    assertTrue(gRow.getCell(0).getCellStyle().getWrapText(),
                        "Long Huongdan row " + (r + 1) + " should have wrapText enabled");
                    checkedLongGuideRow = true;
                }
            }
            assertTrue(checkedLongGuideRow, "Expected at least one long wrapped row in Huongdan");

            // Fill numeric counts ONLY on Row 5 (sample row) and pasted rows in Rows 6..8
            // Row 5 (idx 4): 7480201 Ngành CNTT
            hn.getRow(4).getCell(4).setCellValue(454);
            hn.getRow(4).getCell(5).setCellValue(730);

            // Row 6 (idx 5): 7480201 CNTT hệ CLC (same 7-digit code, different track name!)
            hn.getRow(5).getCell(1).setCellValue("7480201");
            hn.getRow(5).getCell(2).setCellValue("Chương trình Công nghệ thông tin hệ CLC");
            hn.getRow(5).getCell(3).setCellValue("Khối Kỹ thuật");
            hn.getRow(5).getCell(4).setCellValue(114);
            hn.getRow(5).getCell(5).setCellValue(184);

            // Row 7 (idx 6): 7340115 Marketing
            hn.getRow(6).getCell(1).setCellValue("7340115");
            hn.getRow(6).getCell(2).setCellValue("Ngành Marketing");
            hn.getRow(6).getCell(3).setCellValue("Khối Kinh tế & TT");
            hn.getRow(6).getCell(4).setCellValue(238);
            hn.getRow(6).getCell(5).setCellValue(280);

            // Row 8 (idx 7): Custom brand-new major row
            hn.getRow(7).getCell(1).setCellValue("7480199");
            hn.getRow(7).getCell(2).setCellValue("Ngành mới thử nghiệm");
            hn.getRow(7).getCell(3).setCellValue("Khối Kỹ thuật");
            hn.getRow(7).getCell(4).setCellValue(40);
            hn.getRow(7).getCell(5).setCellValue(46);

            // Add a manual "Tổng cộng" footer row below TT=40 that must be ignored
            Row footerRow = hn.createRow(45);
            footerRow.createCell(2).setCellValue("Tổng cộng");
            footerRow.createCell(4).setCellValue(9999);
            footerRow.createCell(5).setCellValue(9999);

            FormulaEvaluator eval = wb.getCreationHelper().createFormulaEvaluator();
            KpiT103Controller.SheetData parsed = KpiT103Controller.parseSheet(hn, eval, "HN");

            // 4 non-zero rows (remaining TT blank rows skipped, Tổng cộng footer ignored)
            assertEquals(4, parsed.majors.size());

            // Technical = 730 + 184 + 46 = 960 total, 454 + 114 + 40 = 608 graduated -> 63.33%
            assertEquals(960, parsed.technical.finalStudents);
            assertEquals(608, parsed.technical.graduatedStudents);
            assertEquals(63.33, parsed.technical.rateByFinal, 0.001);

            // Economics = 280 total, 238 graduated -> 85.00%
            assertEquals(280, parsed.economics.finalStudents);
            assertEquals(238, parsed.economics.graduatedStudents);
            assertEquals(85.0, parsed.economics.rateByFinal, 0.001);
        }
    }

    @Test
    void legacyEightColumnVerticalSheetStillParsesCleanly() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            Sheet hn = wb.createSheet("HN");
            Row header = hn.createRow(3);
            header.createCell(0).setCellValue("TT");
            header.createCell(1).setCellValue("Mã ngành /\nCTĐT");
            header.createCell(2).setCellValue("Tên ngành / Chương trình đào tạo (Hệ Đại học)");
            header.createCell(3).setCellValue("Khối ngành");
            header.createCell(4).setCellValue("Số SV đầu khóa");
            header.createCell(5).setCellValue("Số SV cuối khóa");
            header.createCell(6).setCellValue("Số SV đủ ĐK\nxét tốt nghiệp");
            header.createCell(7).setCellValue("Số SV tốt nghiệp\nđúng hạn");

            Row r5 = hn.createRow(4);
            r5.createCell(0).setCellValue(1);
            r5.createCell(1).setCellValue("7480201");
            r5.createCell(2).setCellValue("Ngành Công nghệ thông tin");
            r5.createCell(3).setCellValue("Khối Kỹ thuật");
            r5.createCell(4).setCellValue(806);
            r5.createCell(5).setCellValue(730);
            r5.createCell(6).setCellValue(454);
            r5.createCell(7).setCellValue(454);

            Row r6 = hn.createRow(5);
            r6.createCell(0).setCellValue(2);
            r6.createCell(1).setCellValue("7340115");
            r6.createCell(2).setCellValue("Ngành Marketing");
            r6.createCell(3).setCellValue("Khối Kinh tế & TT");
            r6.createCell(4).setCellValue(300);
            r6.createCell(5).setCellValue(280);
            r6.createCell(6).setCellValue(240);
            r6.createCell(7).setCellValue(238);

            FormulaEvaluator eval = wb.getCreationHelper().createFormulaEvaluator();
            KpiT103Controller.SheetData parsed = KpiT103Controller.parseSheet(hn, eval, "HN");

            assertEquals(2, parsed.majors.size());
            assertEquals(806, parsed.technical.initialStudents);
            assertEquals(730, parsed.technical.finalStudents);
            assertEquals(454, parsed.technical.eligibleStudents);
            assertEquals(454, parsed.technical.graduatedStudents);
            assertEquals(62.19, parsed.technical.rateByFinal, 0.001);
            assertEquals(300, parsed.economics.initialStudents);
            assertEquals(280, parsed.economics.finalStudents);
            assertEquals(240, parsed.economics.eligibleStudents);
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
