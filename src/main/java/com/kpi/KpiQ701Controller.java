package com.kpi;

import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * KpiQ701Controller - REST Controller for KPI Q7.01
 * "Tỷ lệ GV cơ hữu/ SV (FTE)" = FULLTIME_LECTURERS / TOTAL_STUDENTS (raw decimal)
 */
@RestController
@RequestMapping({"/api/kpi/q701", "/kpi/q701", "/api/kpi/calculate/q701", "/kpi/calculate/q701"})
public class KpiQ701Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiQ701Controller.class);

    @Autowired
    private KpiQ701CalculationService calculationService;

    /**
     * Triggers recalculation of KPI Q7.01 from approved institutional base metrics.
     * Supports both POST and GET for seamless UI integration.
     *
     * @param periodCode Optional school-year period code (e.g. SCHOOLYEAR_2025-2026)
     */
    @RequestMapping(value = {"", "/recalculate", "/calculate"}, method = {RequestMethod.GET, RequestMethod.POST}, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> recalculate(@RequestParam(value = "periodCode", required = false) String periodCode) {
        log.info("Received recalculation request for KPI Q7.01 (periodCode={})", periodCode);
        try {
            JSONObject result = calculationService.calculateAndSaveQ701(periodCode);
            return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .body(result.toString());
        } catch (Exception e) {
            log.error("Error triggering Q7.01 recalculation: ", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", e.getMessage());
            return ResponseEntity.status(500)
                .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .body(err.toString());
        }
    }

    /**
     * Retrieves breakdown of the two component base metrics (FULLTIME_LECTURERS & TOTAL_STUDENTS)
     * and the current computed/saved Q7.01 ratio for a period.
     */
    @GetMapping(value = "/breakdown", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> getBreakdown(@RequestParam(value = "periodCode", required = false) String periodCode) {
        try {
            JSONObject result = calculationService.getBreakdown(periodCode);
            return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .body(result.toString());
        } catch (Exception e) {
            log.error("Error getting Q7.01 breakdown: ", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", e.getMessage());
            return ResponseEntity.status(500)
                .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .body(err.toString());
        }
    }
}
