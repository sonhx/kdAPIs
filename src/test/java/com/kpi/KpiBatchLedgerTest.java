package com.kpi;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class KpiBatchLedgerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private KpiSourcePrecedenceService sourcePrecedenceService;

    @Mock
    private KpiBatchLedgerService batchLedgerService;

    @InjectMocks
    private KpiShortFormController controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
        when(jdbcTemplate.queryForList(contains("kpi_short_form_entries"), any(Object[].class)))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("kpi_short_form_entries"), anyString()))
                .thenReturn(Collections.emptyList());
        when(sourcePrecedenceService.getPeriodSourceStatus(anyString(), anyString()))
                .thenReturn(null);
        when(sourcePrecedenceService.checkConflict(anyString(), anyString(), anyString(), anyBoolean()))
                .thenReturn(KpiSourcePrecedenceService.ConflictCheckResult.ok());
        when(sourcePrecedenceService.applyShortFormValue(anyString(), anyString(), anyDouble(), anyString(), anyString(), any()))
                .thenReturn(new KpiSourcePrecedenceService.SyncOutcome(true, false, false, null, null, KpiSourcePrecedenceService.PROFILE_ADMIN_SHORT));
        when(batchLedgerService.isPeriodApproved(anyString(), anyString())).thenReturn(false);
    }

    // -------------------------------------------------------------------------
    // 1. Policy Registry Tests
    // -------------------------------------------------------------------------
    @Test
    void policyRegistryMapsAllKpiArchetypesCorrectly() {
        assertEquals(KpiBatchPolicyRegistry.AccumulationPolicy.ADDITIVE_COUNT,
                KpiBatchPolicyRegistry.getPolicy("N3.01", "ADMIN_SHORT"));
        assertEquals(KpiBatchPolicyRegistry.AccumulationPolicy.ROSTER_UNION,
                KpiBatchPolicyRegistry.getPolicy("N3.01", "DEPT_LONG"));
        assertEquals(KpiBatchPolicyRegistry.AccumulationPolicy.ADDITIVE_RATIO,
                KpiBatchPolicyRegistry.getPolicy("K6.03", "ADMIN_SHORT"));
        assertEquals(KpiBatchPolicyRegistry.AccumulationPolicy.ADDITIVE_RATIO,
                KpiBatchPolicyRegistry.getPolicy("K6.05", "DEPT_LONG"));
        assertEquals(KpiBatchPolicyRegistry.AccumulationPolicy.ADDITIVE_AVG_RATIO,
                KpiBatchPolicyRegistry.getPolicy("G2.05", "ADMIN_SHORT"));
        assertEquals(KpiBatchPolicyRegistry.AccumulationPolicy.WEIGHTED_SCORE,
                KpiBatchPolicyRegistry.getPolicy("G2.09", "ADMIN_SHORT"));
        assertEquals(KpiBatchPolicyRegistry.AccumulationPolicy.DEDICATED_MULTI_SLOT,
                KpiBatchPolicyRegistry.getPolicy("G2.04", "DEPT_LONG"));
        assertEquals(KpiBatchPolicyRegistry.AccumulationPolicy.REPLACE_ONLY,
                KpiBatchPolicyRegistry.getPolicy("D8.06", "ADMIN_SHORT"));

        // Weighted score only allows append when sample size is known
        assertFalse(KpiBatchPolicyRegistry.isAppendAllowed("G2.09", "ADMIN_SHORT", false));
        assertTrue(KpiBatchPolicyRegistry.isAppendAllowed("G2.09", "ADMIN_SHORT", true));
        assertFalse(KpiBatchPolicyRegistry.isAppendAllowed("D8.06", "ADMIN_SHORT", true));
        assertTrue(KpiBatchPolicyRegistry.isAppendAllowed("K6.03", "ADMIN_SHORT", false));
    }

    // -------------------------------------------------------------------------
    // 2. Pure Mathematical Aggregation Tests
    // -------------------------------------------------------------------------
    @Test
    void computeAggregateHandlesDisjointRatioSharedDenominatorCountAndWeightedScore() {
        // RATIO disjoint: 15/30 + 20/40 = 35/70 = 50%
        KpiBatchLedgerService.BatchRecord r1 = makeRatioBatch("b1", 1, "Khoa CNTT", 15.0, 30.0, false);
        KpiBatchLedgerService.BatchRecord r2 = makeRatioBatch("b2", 2, "Khoa ĐTVT", 20.0, 40.0, false);
        KpiBatchLedgerService.AggregateSnapshot ratioSnap =
                KpiBatchLedgerService.computeAggregate(KpiShortFormController.ShortShape.RATIO, List.of(r1, r2));
        assertNull(ratioSnap.error);
        assertEquals(2, ratioSnap.activeBatchCount);
        assertEquals(35.0, ratioSnap.numerator, 0.001);
        assertEquals(70.0, ratioSnap.denominator, 0.001);
        assertEquals(50.0, ratioSnap.computedValue, 0.001);

        // RATIO shared denominator: 50/1000 + 30/1000 (shared=true) = 80/1000 = 8%
        KpiBatchLedgerService.BatchRecord s1 = makeRatioBatch("s1", 1, "Cơ sở HN", 50.0, 1000.0, false);
        KpiBatchLedgerService.BatchRecord s2 = makeRatioBatch("s2", 2, "Cơ sở HCM", 30.0, 1000.0, true);
        KpiBatchLedgerService.AggregateSnapshot sharedSnap =
                KpiBatchLedgerService.computeAggregate(KpiShortFormController.ShortShape.RATIO, List.of(s1, s2));
        assertNull(sharedSnap.error);
        assertTrue(sharedSnap.sharedDenominator);
        assertEquals(80.0, sharedSnap.numerator, 0.001);
        assertEquals(1000.0, sharedSnap.denominator, 0.001);
        assertEquals(8.0, sharedSnap.computedValue, 0.001);

        // RATIO overflow: 700/1000 + 500/1000 (shared=true) -> 1200 > 1000 -> error
        KpiBatchLedgerService.BatchRecord o1 = makeRatioBatch("o1", 1, "A", 700.0, 1000.0, true);
        KpiBatchLedgerService.BatchRecord o2 = makeRatioBatch("o2", 2, "B", 500.0, 1000.0, true);
        KpiBatchLedgerService.AggregateSnapshot overflowSnap =
                KpiBatchLedgerService.computeAggregate(KpiShortFormController.ShortShape.RATIO, List.of(o1, o2));
        assertNotNull(overflowSnap.error);
        assertTrue(overflowSnap.error.contains("lớn hơn"));

        // COUNT: 12 + 8 + 5 = 25
        KpiBatchLedgerService.BatchRecord c1 = makeCountBatch("c1", 1, 12.0);
        KpiBatchLedgerService.BatchRecord c2 = makeCountBatch("c2", 2, 8.0);
        KpiBatchLedgerService.BatchRecord c3 = makeCountBatch("c3", 3, 5.0);
        KpiBatchLedgerService.AggregateSnapshot countSnap =
                KpiBatchLedgerService.computeAggregate(KpiShortFormController.ShortShape.COUNT, List.of(c1, c2, c3));
        assertNull(countSnap.error);
        assertEquals(25.0, countSnap.computedValue, 0.001);

        // WEIGHTED_SCORE: (4.0 * 100 + 4.6 * 300) / 400 = 1780 / 400 = 4.45
        KpiBatchLedgerService.BatchRecord sc1 = makeScoreBatch("sc1", 1, 4.0, 100);
        KpiBatchLedgerService.BatchRecord sc2 = makeScoreBatch("sc2", 2, 4.6, 300);
        KpiBatchLedgerService.AggregateSnapshot scoreSnap =
                KpiBatchLedgerService.computeAggregate(KpiShortFormController.ShortShape.SCORE, List.of(sc1, sc2));
        assertNull(scoreSnap.error);
        assertEquals(4.45, scoreSnap.computedValue, 0.001);
        assertEquals(400, scoreSnap.sampleSize);

        // WEIGHTED_SCORE without sample_size -> blocked with clear Vietnamese error
        KpiBatchLedgerService.BatchRecord scNoSample = makeScoreBatch("sc3", 2, 4.6, null);
        KpiBatchLedgerService.AggregateSnapshot badScoreSnap =
                KpiBatchLedgerService.computeAggregate(KpiShortFormController.ShortShape.SCORE, List.of(sc1, scNoSample));
        assertNotNull(badScoreSnap.error);
        assertTrue(badScoreSnap.error.contains("số phiếu khảo sát"));
    }

    // -------------------------------------------------------------------------
    // 3. Guardrail Evaluation Tests (SHA-256, Filename, Org, Denominator Trap)
    // -------------------------------------------------------------------------
    @Test
    void evaluatePreviewDetectsAllSafetyGuardrails() {
        KpiBatchLedgerService realService = new KpiBatchLedgerService(null);
        String hashA = KpiBatchLedgerService.computeSha256("excel-bytes-v1".getBytes(StandardCharsets.UTF_8));

        KpiBatchLedgerService.BatchRecord existing = makeRatioBatch("batch-1", 1, "Khoa CNTT", 15.0, 500.0, false);
        existing.fileName = "khoa_cntt.xlsx";
        existing.fileSha256 = hashA;
        existing.sourceOrgId = "ORG_CNTT";

        // 1. Missing mode when >= 1 active batch -> requiresModeSelection = true
        KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
        incoming.kpiCode = "K6.03";
        incoming.periodCode = "ANNUAL_2026";
        incoming.inputProfile = "ADMIN_SHORT";
        incoming.shortShape = KpiShortFormController.ShortShape.RATIO;
        incoming.numerator = 15.0;
        incoming.denominator = 500.0;
        incoming.computedValue = 3.0;
        incoming.fileName = "khoa_cntt.xlsx";
        incoming.fileSha256 = hashA;
        incoming.batchLabel = "Khoa CNTT";
        incoming.sourceOrgId = "ORG_CNTT";

        KpiBatchLedgerService.PreviewReport modeReq =
                realService.evaluatePreview(incoming, null, null, List.of(existing));
        assertTrue(modeReq.requiresModeSelection);
        assertEquals(3.0, modeReq.before.computedValue, 0.001);
        assertEquals(3.0, modeReq.appendProjection.computedValue, 0.001);

        // 2. APPEND identical SHA-256 -> flags DUPLICATE_FILE_HASH suggesting REPLACE_BATCH
        KpiBatchLedgerService.PreviewReport dupHash =
                realService.evaluatePreview(incoming, KpiBatchLedgerService.UploadMode.APPEND, null, List.of(existing));
        assertFalse(dupHash.requiresModeSelection);
        assertTrue(dupHash.warnings.stream().anyMatch(w -> "DUPLICATE_FILE_HASH".equals(w.code)
                && "REPLACE_BATCH".equals(w.suggestedMode)
                && "batch-1".equals(w.suggestedTargetBatchId)));

        // 3. APPEND modified file (different hash) with same filename, same org, & repeated denominator
        incoming.fileSha256 = KpiBatchLedgerService.computeSha256("excel-bytes-v2".getBytes(StandardCharsets.UTF_8));
        incoming.numerator = 25.0;
        incoming.denominator = 500.0; // same denominator -> triggers REPEATED_DENOMINATOR_WARNING
        KpiBatchLedgerService.PreviewReport multiWarn =
                realService.evaluatePreview(incoming, KpiBatchLedgerService.UploadMode.APPEND, null, List.of(existing));
        Set<String> codes = new HashSet<>();
        for (KpiBatchLedgerService.GuardrailIssue w : multiWarn.warnings) codes.add(w.code);
        assertTrue(codes.contains("DUPLICATE_FILENAME"));
        assertTrue(codes.contains("DUPLICATE_SOURCE_ORG"));
        assertTrue(codes.contains("REPEATED_DENOMINATOR_WARNING"));

        // 4. REPLACE_BATCH calculates exact replacement diff without warnings
        KpiBatchLedgerService.BatchRecord existing2 = makeRatioBatch("batch-2", 2, "Khoa ĐTVT", 20.0, 500.0, false);
        KpiBatchLedgerService.PreviewReport replaceOne =
                realService.evaluatePreview(incoming, KpiBatchLedgerService.UploadMode.REPLACE_BATCH, "batch-1", List.of(existing, existing2));
        assertFalse(replaceOne.hasHardErrors());
        assertFalse(replaceOne.hasWarnings());
        assertEquals(45.0, replaceOne.after.numerator, 0.001); // 25 (replaced) + 20 (kept)
        assertEquals(1000.0, replaceOne.after.denominator, 0.001);
        assertEquals(4.5, replaceOne.after.computedValue, 0.001);

        // 5. REPLACE_ALL over >= 2 active batches -> raises REPLACE_ALL_MULTI_BATCH warning
        KpiBatchLedgerService.PreviewReport replaceAll =
                realService.evaluatePreview(incoming, KpiBatchLedgerService.UploadMode.REPLACE_ALL, null, List.of(existing, existing2));
        assertTrue(replaceAll.warnings.stream().anyMatch(w -> "REPLACE_ALL_MULTI_BATCH".equals(w.code)));
        assertEquals(1, replaceAll.after.activeBatchCount);
        assertEquals(25.0, replaceAll.after.numerator, 0.001);
    }

    // -------------------------------------------------------------------------
    // 4. Controller Endpoint Integration Tests (Dry-Run, Mode Gate, Commit, Delete, Restore, Lock)
    // -------------------------------------------------------------------------
    @Test
    void controllerEnforcesDryRunModeRequiredWarningsCommitDeleteAndApprovalLock() throws Exception {
        KpiBatchLedgerService realHelper = new KpiBatchLedgerService(null);
        KpiBatchLedgerService.BatchRecord b1 = makeRatioBatch("batch-1", 1, "Khoa CNTT", 15.0, 30.0, false);

        when(batchLedgerService.listBatches("K6.03", "ANNUAL_2026", "ADMIN_SHORT", false))
                .thenReturn(List.of(b1));
        when(batchLedgerService.listBatches("K6.03", "ANNUAL_2026", "ADMIN_SHORT", true))
                .thenReturn(List.of(b1));
        when(batchLedgerService.evaluatePreview(any(), any(), any(), anyList()))
                .thenAnswer(inv -> realHelper.evaluatePreview(
                        inv.getArgument(0), inv.getArgument(1), inv.getArgument(2), inv.getArgument(3)));

        // A. Dry-run returns PREVIEW without writing to DB
        MvcResult previewRes = mockMvc.perform(post("/kpi/short/K6.03/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"ANNUAL_2026\",\"numerator\":20,\"denominator\":40,\"upload_mode\":\"APPEND\",\"batch_label\":\"Khoa ĐTVT\",\"dry_run\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PREVIEW"))
                .andExpect(jsonPath("$.preview.before.computed_value").value(50.0))
                .andExpect(jsonPath("$.preview.after.computed_value").value(50.0))
                .andExpect(jsonPath("$.preview.after.numerator").value(35.0))
                .andExpect(jsonPath("$.preview.after.denominator").value(70.0))
                .andReturn();
        assertNotNull(previewRes);
        verify(batchLedgerService, never()).commitBatch(any(), any(), any(), any());

        // B. Omitting upload_mode when >= 1 active batch exists -> HTTP 409 MODE_REQUIRED
        mockMvc.perform(post("/kpi/short/K6.03/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"ANNUAL_2026\",\"numerator\":20,\"denominator\":40}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value("CONFLICT"))
                .andExpect(jsonPath("$.conflict_type").value("MODE_REQUIRED"));

        // C. APPEND with repeated denominator (30 == 30) without confirm_warnings -> HTTP 409 WARNINGS_REQUIRE_CONFIRMATION
        mockMvc.perform(post("/kpi/short/K6.03/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"ANNUAL_2026\",\"numerator\":10,\"denominator\":30,\"upload_mode\":\"APPEND\",\"batch_label\":\"Khoa KT\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value("CONFLICT"))
                .andExpect(jsonPath("$.conflict_type").value("WARNINGS_REQUIRE_CONFIRMATION"));

        // D. Clean APPEND commits & syncs accumulated total (35/70 = 50%)
        KpiBatchLedgerService.BatchRecord b2 = makeRatioBatch("batch-2", 2, "Khoa ĐTVT", 20.0, 40.0, false);
        KpiBatchLedgerService.AggregateSnapshot aggAfter =
                KpiBatchLedgerService.computeAggregate(KpiShortFormController.ShortShape.RATIO, List.of(b1, b2));
        when(batchLedgerService.commitBatch(any(), eq(KpiBatchLedgerService.UploadMode.APPEND), isNull(), anyList()))
                .thenReturn(new KpiBatchLedgerService.CommitOutcome(
                        "op-1", KpiBatchLedgerService.UploadMode.APPEND, b2, List.of(b1, b2), aggAfter, List.of()));

        mockMvc.perform(post("/kpi/short/K6.03/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"ANNUAL_2026\",\"numerator\":20,\"denominator\":40,\"upload_mode\":\"APPEND\",\"batch_label\":\"Khoa ĐTVT\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_batch_count").value(2))
                .andExpect(jsonPath("$.active_value").value(50.0));

        verify(sourcePrecedenceService, times(1)).applyShortFormValue(
                eq("K6.03"), eq("ANNUAL_2026"), eq(50.0), contains("Tổng hợp từ 2 đợt"), eq("ADMIN_SHORT_MANUAL"), any());

        // E. Delete single batch recomputes remaining batch
        KpiBatchLedgerService.AggregateSnapshot aggB1 =
                KpiBatchLedgerService.computeAggregate(KpiShortFormController.ShortShape.RATIO, List.of(b1));
        when(batchLedgerService.deleteBatch("K6.03", "ANNUAL_2026", "ADMIN_SHORT", KpiShortFormController.ShortShape.RATIO, "batch-2", 1, null, null))
                .thenReturn(new KpiBatchLedgerService.MutationOutcome("op-del", "DELETE_BATCH", List.of(b1), aggB1, List.of("batch-2"), null));

        mockMvc.perform(delete("/kpi/short/K6.03/batches/batch-2")
                        .param("period", "ANNUAL_2026")
                        .param("actor_id", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_value").value(50.0));

        // F. Restore archived batch recomputes 2 batches
        when(batchLedgerService.restoreBatchOrOperation("K6.03", "ANNUAL_2026", "ADMIN_SHORT",
                KpiShortFormController.ShortShape.RATIO, "op-del", null, 1, null))
                .thenReturn(new KpiBatchLedgerService.MutationOutcome("op-rest", "RESTORE", List.of(b1, b2), aggAfter, List.of("batch-2"), null));

        mockMvc.perform(post("/kpi/short/K6.03/batches/restore")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"ANNUAL_2026\",\"operation_id\":\"op-del\",\"actor_id\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_value").value(50.0));

        // G. Approved/locked period blocks all mutations with HTTP 409 PERIOD_APPROVED
        when(batchLedgerService.isPeriodApproved("K6.03", "ANNUAL_2026")).thenReturn(true);
        mockMvc.perform(post("/kpi/short/K6.03/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"ANNUAL_2026\",\"numerator\":20,\"denominator\":40,\"upload_mode\":\"APPEND\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.conflict_type").value("PERIOD_APPROVED"));
    }

    // -------------------------------------------------------------------------
    // 5. Phase 2 Wave 2A: Cross-Batch Roster Natural-Key Duplicate Detection
    // -------------------------------------------------------------------------
    @Test
    void detectRosterOverlapIdentifiesDuplicateKeysAndSuggestsReplaceBatch() {
        KpiBatchLedgerService realService = new KpiBatchLedgerService(null);
        KpiBatchLedgerService.BatchRecord b1 = makeCountBatch("b-cntt", 1, 3.0);
        b1.batchLabel = "Khoa CNTT";
        KpiBatchLedgerService.BatchRecord b2 = makeCountBatch("b-dtvt", 2, 2.0);
        b2.batchLabel = "Khoa ĐTVT";

        Map<String, Set<String>> existingByBatch = new LinkedHashMap<>();
        existingByBatch.put("b-cntt", Set.of("CODE:DT-001", "CODE:DT-002", "CODE:DT-003"));
        existingByBatch.put("b-dtvt", Set.of("CODE:DT-101", "CODE:DT-102"));

        Map<String, String> incomingKeys = new LinkedHashMap<>();
        incomingKeys.put("CODE:DT-001", "DT-001");
        incomingKeys.put("CODE:DT-002", "DT-002");
        incomingKeys.put("CODE:DT-004", "DT-004");

        // In APPEND mode (excludeBatchId = null): detects 2/3 duplicates pointing to Khoa CNTT
        KpiBatchLedgerService.RosterOverlapResult overlap = KpiBatchLedgerService.detectRosterOverlap(
                incomingKeys, existingByBatch, List.of(b1, b2), null
        );
        assertEquals(3, overlap.totalIncomingRows);
        assertEquals(2, overlap.duplicateCount);
        assertEquals(1, overlap.uniqueNewCount);
        assertEquals("b-cntt", overlap.mostOverlappingBatchId);
        assertTrue(overlap.mostOverlappingBatchLabel.contains("Khoa CNTT"));
        assertTrue(overlap.duplicateKeys.contains("CODE:DT-001"));
        assertTrue(overlap.duplicateKeys.contains("CODE:DT-002"));

        // Attach to PreviewReport -> produces DUPLICATE_ROSTER_KEYS warning suggesting REPLACE_BATCH
        KpiBatchLedgerService.IncomingBatch in = new KpiBatchLedgerService.IncomingBatch();
        in.kpiCode = "N3.01";
        in.periodCode = "SCHOOLYEAR_2025-2026";
        in.inputProfile = "DEPT_LONG";
        in.shortShape = KpiShortFormController.ShortShape.COUNT;
        in.numerator = 1.0; // after skipping 2 duplicates
        in.computedValue = 1.0;

        KpiBatchLedgerService.PreviewReport preview = realService.evaluatePreview(
                in, KpiBatchLedgerService.UploadMode.APPEND, null, List.of(b1, b2)
        );
        KpiBatchLedgerService.attachRosterOverlapWarning(preview, overlap, "đề tài NCKH");

        assertTrue(preview.warnings.stream().anyMatch(w -> "DUPLICATE_ROSTER_KEYS".equals(w.code)
                && "REPLACE_BATCH".equals(w.suggestedMode)
                && "b-cntt".equals(w.suggestedTargetBatchId)));

        JSONObject previewJson = KpiBatchLedgerService.previewToJson(preview);
        assertEquals(2, previewJson.getJSONObject("roster_overlap").getInt("duplicate_count"));
        assertEquals(1, previewJson.getJSONObject("roster_overlap").getInt("unique_new_count"));

        // In REPLACE_BATCH targeting b-cntt (excludeBatchId = "b-cntt"): 0 overlaps!
        KpiBatchLedgerService.RosterOverlapResult replaceOverlap = KpiBatchLedgerService.detectRosterOverlap(
                incomingKeys, existingByBatch, List.of(b1, b2), "b-cntt"
        );
        assertEquals(0, replaceOverlap.duplicateCount);
        assertEquals(3, replaceOverlap.uniqueNewCount);
    }

    @Test
    void summaryFacadeEnforcesDryRunModeGateCommitAndApprovalLock() {
        KpiBatchLedgerService spySvc = spy(new KpiBatchLedgerService(null));
        KpiBatchLedgerService.BatchRecord b1 = makeRatioBatch("b-1", 1, "Cơ sở HN", 200.0, 400.0, false);
        b1.kpiCode = "T1.02";
        b1.periodCode = "SCHOOLYEAR_2025-2026";
        b1.inputProfile = "DEPT_LONG";

        doReturn(false).when(spySvc).isPeriodApproved("T1.02", "SCHOOLYEAR_2025-2026");
        doReturn(List.of(b1)).when(spySvc).listBatches("T1.02", "SCHOOLYEAR_2025-2026", "DEPT_LONG", false);

        KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
        incoming.kpiCode = "T1.02";
        incoming.periodCode = "SCHOOLYEAR_2025-2026";
        incoming.reportPeriodLabel = "2025-2026";
        incoming.inputProfile = "DEPT_LONG";
        incoming.shortShape = KpiShortFormController.ShortShape.RATIO;
        incoming.numerator = 150.0;
        incoming.denominator = 200.0;
        incoming.computedValue = 75.0;
        incoming.batchLabel = "Cơ sở TP.HCM";
        incoming.fileName = "hcm.xlsx";

        // 1. Dry-run returns PREVIEW with exact Before -> After diff (350/600 = 58.33%)
        var dryRes = spySvc.executeSummaryMultiBatchUpload(
                incoming, KpiBatchLedgerService.UploadMode.APPEND, null, true, false, "%", null, null, org.json.JSONObject::new);
        assertEquals(200, dryRes.getStatusCode().value());
        org.json.JSONObject dryJson = new org.json.JSONObject(dryRes.getBody());
        assertEquals("PREVIEW", dryJson.getString("status"));
        assertEquals(58.33, dryJson.getJSONObject("preview").getJSONObject("after").getDouble("computed_value"), 0.01);

        // 2. Missing upload_mode when active batch exists -> 409 MODE_REQUIRED
        var conflictRes = spySvc.executeSummaryMultiBatchUpload(
                incoming, null, null, false, false, "%", null, null, org.json.JSONObject::new);
        assertEquals(409, conflictRes.getStatusCode().value());
        assertEquals("MODE_REQUIRED", new org.json.JSONObject(conflictRes.getBody()).getString("conflict_type"));

        // 3. Approved period blocks mutation -> 409 PERIOD_APPROVED
        doReturn(true).when(spySvc).isPeriodApproved("T1.02", "SCHOOLYEAR_2025-2026");
        var lockedRes = spySvc.executeSummaryMultiBatchUpload(
                incoming, KpiBatchLedgerService.UploadMode.APPEND, null, false, true, "%", null, null, org.json.JSONObject::new);
        assertEquals(409, lockedRes.getStatusCode().value());
        assertEquals("PERIOD_APPROVED", new org.json.JSONObject(lockedRes.getBody()).getString("conflict_type"));
    }

    @Test
    void replaceOnlyAndWeightedScoreEnforceAccumulationPolicies() {
        KpiBatchLedgerService realSvc = new KpiBatchLedgerService(null);

        // 1. REPLACE_ONLY (K6.01, K6.02, D8.06): APPEND is blocked, REPLACE_ALL succeeds
        for (String code : List.of("K6.01", "K6.02", "D8.06")) {
            assertEquals(KpiBatchPolicyRegistry.AccumulationPolicy.REPLACE_ONLY,
                    KpiBatchPolicyRegistry.getPolicy(code, "DEPT_LONG"));
            assertFalse(KpiBatchPolicyRegistry.isAppendAllowed(code, "DEPT_LONG", true));

            KpiBatchLedgerService.BatchRecord existing = makeCountBatch("b-" + code, 1, 3.0);
            existing.kpiCode = code;
            existing.periodCode = "ANNUAL_2026";
            existing.inputProfile = "DEPT_LONG";

            KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
            incoming.kpiCode = code;
            incoming.periodCode = "ANNUAL_2026";
            incoming.inputProfile = "DEPT_LONG";
            incoming.shortShape = KpiShortFormController.ShortShape.COUNT;
            incoming.numerator = 4.0;
            incoming.computedValue = 4.0;

            KpiBatchLedgerService.PreviewReport appendPreview =
                    realSvc.evaluatePreview(incoming, KpiBatchLedgerService.UploadMode.APPEND, null, List.of(existing));
            assertFalse(appendPreview.appendAllowed);
            assertTrue(appendPreview.hasHardErrors());
            assertTrue(appendPreview.hardErrors.stream().anyMatch(e -> "APPEND_NOT_ALLOWED".equals(e.code)));

            KpiBatchLedgerService.PreviewReport replacePreview =
                    realSvc.evaluatePreview(incoming, KpiBatchLedgerService.UploadMode.REPLACE_ALL, null, List.of(existing));
            assertFalse(replacePreview.hasHardErrors());
            assertEquals(4.0, replacePreview.after.computedValue, 0.001);
        }

        // 2. WEIGHTED_SCORE (T1.07): unweighted APPEND blocked; weighted APPEND computes exact mean
        KpiBatchLedgerService.BatchRecord t1NoSample = makeScoreBatch("t1-a", 1, 4.0, null);
        t1NoSample.kpiCode = "T1.07";
        t1NoSample.inputProfile = "DEPT_LONG";

        KpiBatchLedgerService.IncomingBatch inNoSample = new KpiBatchLedgerService.IncomingBatch();
        inNoSample.kpiCode = "T1.07";
        inNoSample.periodCode = "TERM_2025-2026_HK1";
        inNoSample.inputProfile = "DEPT_LONG";
        inNoSample.shortShape = KpiShortFormController.ShortShape.SCORE;
        inNoSample.scoreValue = 4.8;
        inNoSample.sampleSize = null;
        inNoSample.computedValue = 4.8;

        KpiBatchLedgerService.PreviewReport unweighted =
                realSvc.evaluatePreview(inNoSample, KpiBatchLedgerService.UploadMode.APPEND, null, List.of(t1NoSample));
        assertFalse(unweighted.appendAllowed);
        assertTrue(unweighted.hasHardErrors());

        KpiBatchLedgerService.BatchRecord t1WithSample = makeScoreBatch("t1-b", 1, 4.0, 100);
        t1WithSample.kpiCode = "T1.07";
        t1WithSample.inputProfile = "DEPT_LONG";
        inNoSample.sampleSize = 300;

        KpiBatchLedgerService.PreviewReport weighted =
                realSvc.evaluatePreview(inNoSample, KpiBatchLedgerService.UploadMode.APPEND, null, List.of(t1WithSample));
        assertTrue(weighted.appendAllowed);
        assertFalse(weighted.hasHardErrors());
        assertEquals(4.6, weighted.after.computedValue, 0.001);
        assertEquals(400, weighted.after.sampleSize);
    }

    // Helpers
    private static KpiBatchLedgerService.BatchRecord makeRatioBatch(
            String id, int no, String label, double num, double den, boolean sharedDen) {
        KpiBatchLedgerService.BatchRecord b = new KpiBatchLedgerService.BatchRecord();
        b.batchId = id;
        b.kpiCode = "K6.03";
        b.periodCode = "ANNUAL_2026";
        b.inputProfile = "ADMIN_SHORT";
        b.batchNo = no;
        b.batchLabel = label;
        b.status = KpiBatchLedgerService.STATUS_ACTIVE;
        b.shortShape = "RATIO";
        b.numerator = num;
        b.denominator = den;
        b.sharedDenominator = sharedDen;
        b.computedValue = Math.round((num * 100.0 / den) * 100.0) / 100.0;
        return b;
    }

    private static KpiBatchLedgerService.BatchRecord makeCountBatch(String id, int no, double count) {
        KpiBatchLedgerService.BatchRecord b = new KpiBatchLedgerService.BatchRecord();
        b.batchId = id;
        b.kpiCode = "N3.01";
        b.periodCode = "SCHOOLYEAR_2025-2026";
        b.inputProfile = "ADMIN_SHORT";
        b.batchNo = no;
        b.batchLabel = "Đợt " + no;
        b.status = KpiBatchLedgerService.STATUS_ACTIVE;
        b.shortShape = "COUNT";
        b.numerator = count;
        b.computedValue = count;
        return b;
    }

    private static KpiBatchLedgerService.BatchRecord makeScoreBatch(String id, int no, double score, Integer sampleSize) {
        KpiBatchLedgerService.BatchRecord b = new KpiBatchLedgerService.BatchRecord();
        b.batchId = id;
        b.kpiCode = "G2.09";
        b.periodCode = "TERM_2025-2026_HK1";
        b.inputProfile = "ADMIN_SHORT";
        b.batchNo = no;
        b.batchLabel = "Đợt " + no;
        b.status = KpiBatchLedgerService.STATUS_ACTIVE;
        b.shortShape = "SCORE";
        b.scoreValue = score;
        b.sampleSize = sampleSize;
        b.computedValue = score;
        return b;
    }
}
