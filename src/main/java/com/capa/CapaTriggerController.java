package com.capa;

import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * CapaTriggerController — Admin REST APIs for configuring KPI & Survey CAPA
 * auto-trigger thresholds, per-KPI overrides, and running dry-run/live scans.
 * Base Path: /capa/trigger-config
 */
@RestController
@RequestMapping("/capa/trigger-config")
public class CapaTriggerController {

    @Autowired
    private CapaTriggerConfigService configService;

    @Autowired
    private CapaTriggerEvaluationService evaluationService;

    @GetMapping("")
    public String getFullTriggerConfig() {
        JSONObject jout = new JSONObject();
        try {
            JSONObject domainMapJson = new JSONObject();
            for (var e : configService.getDomainConfigMap().entrySet()) {
                domainMapJson.put(e.getKey(), e.getValue());
            }
            jout.put("code", 200);
            jout.put("status", "SUCCESS");
            jout.put("configs", domainMapJson);
            jout.put("config_list", configService.getDomainConfigsAsArray());
            jout.put("kpi_overrides", configService.getKpiOverridesAsArray());
            jout.put("recent_logs", configService.getRecentTriggerLogs(30, null));
        } catch (Exception e) {
            jout.put("code", 500);
            jout.put("description", "Server error: " + e.getMessage());
        }
        return jout.toString();
    }

    @PostMapping("/save")
    public String saveDomainConfigs(@RequestBody String body) {
        JSONObject jout = new JSONObject();
        try {
            JSONObject jin = new JSONObject(body);
            JSONObject configs = jin.has("configs") ? jin.getJSONObject("configs") : jin;
            String updatedBy = jin.optString("updated_by", "Admin");
            configService.saveDomainConfigs(configs, updatedBy);

            JSONObject domainMapJson = new JSONObject();
            for (var e : configService.getDomainConfigMap().entrySet()) {
                domainMapJson.put(e.getKey(), e.getValue());
            }
            jout.put("code", 200);
            jout.put("status", "SUCCESS");
            jout.put("description", "Đã lưu cấu hình ngưỡng kích hoạt CAPA tự động thành công!");
            jout.put("configs", domainMapJson);
        } catch (Exception e) {
            jout.put("code", 500);
            jout.put("description", "Server error: " + e.getMessage());
        }
        return jout.toString();
    }

    @GetMapping("/kpi-overrides")
    public String listKpiOverrides() {
        JSONObject jout = new JSONObject();
        try {
            JSONArray list = configService.getKpiOverridesAsArray();
            JSONObject byCode = new JSONObject();
            for (int i = 0; i < list.length(); i++) {
                JSONObject o = list.getJSONObject(i);
                byCode.put(o.getString("kpi_code"), o);
            }
            jout.put("code", 200);
            jout.put("status", "SUCCESS");
            jout.put("data", list);
            jout.put("by_code", byCode);
        } catch (Exception e) {
            jout.put("code", 500);
            jout.put("description", "Server error: " + e.getMessage());
        }
        return jout.toString();
    }

    @GetMapping("/kpi-overrides/{kpiCode}")
    public String getKpiOverride(@PathVariable("kpiCode") String kpiCode) {
        JSONObject jout = new JSONObject();
        try {
            JSONObject ov = configService.getKpiOverrideByCode(kpiCode);
            jout.put("code", 200);
            jout.put("status", "SUCCESS");
            jout.put("data", ov != null ? ov : JSONObject.NULL);
        } catch (Exception e) {
            jout.put("code", 500);
            jout.put("description", "Server error: " + e.getMessage());
        }
        return jout.toString();
    }

    @PostMapping("/kpi-overrides/save")
    public String saveKpiOverride(@RequestBody String body) {
        JSONObject jout = new JSONObject();
        try {
            JSONObject jin = new JSONObject(body);
            String updatedBy = jin.optString("updated_by", "Admin");
            JSONObject saved = configService.saveKpiOverride(jin, updatedBy);
            jout.put("code", 200);
            jout.put("status", "SUCCESS");
            jout.put("description", "Đã lưu cấu hình ngưỡng CAPA riêng cho KPI " + jin.optString("kpi_code", ""));
            jout.put("data", saved != null ? saved : JSONObject.NULL);
        } catch (IllegalArgumentException iae) {
            jout.put("code", 400);
            jout.put("description", iae.getMessage());
        } catch (Exception e) {
            jout.put("code", 500);
            jout.put("description", "Server error: " + e.getMessage());
        }
        return jout.toString();
    }

    @DeleteMapping("/kpi-overrides/{kpiCode}")
    public String deleteKpiOverride(@PathVariable("kpiCode") String kpiCode) {
        JSONObject jout = new JSONObject();
        try {
            boolean ok = configService.deleteKpiOverride(kpiCode);
            jout.put("code", 200);
            jout.put("status", "SUCCESS");
            jout.put("deleted", ok);
            jout.put("description", ok
                    ? "Đã đặt lại KPI " + kpiCode + " về cấu hình ngưỡng chung"
                    : "KPI " + kpiCode + " hiện đang sử dụng cấu hình ngưỡng chung");
        } catch (Exception e) {
            jout.put("code", 500);
            jout.put("description", "Server error: " + e.getMessage());
        }
        return jout.toString();
    }

    @PostMapping("/scan")
    public String runTriggerScan(
            @RequestParam(name = "dryRun", required = false, defaultValue = "true") boolean dryRun,
            @RequestParam(name = "domain", required = false, defaultValue = "ALL") String domain,
            @RequestBody(required = false) String body) {
        JSONObject jout = new JSONObject();
        try {
            String triggeredBy = "Admin";
            if (body != null && !body.isBlank()) {
                JSONObject jin = new JSONObject(body);
                if (jin.has("dryRun")) dryRun = jin.optBoolean("dryRun", dryRun);
                if (jin.has("domain")) domain = jin.optString("domain", domain);
                triggeredBy = jin.optString("triggered_by", "Admin");
            }
            JSONObject scanRes = evaluationService.runEvaluationScan(dryRun, triggeredBy, domain);
            jout.put("code", 200);
            jout.put("status", "SUCCESS");
            jout.put("description", dryRun ? "Hoàn tất quét xem trước (Dry-Run)" : "Hoàn tất quét & kích hoạt CAPA tự động");
            jout.put("summary", scanRes.getJSONObject("summary"));
            jout.put("items", scanRes.getJSONArray("items"));
        } catch (Exception e) {
            jout.put("code", 500);
            jout.put("description", "Server error: " + e.getMessage());
        }
        return jout.toString();
    }

    @GetMapping("/logs")
    public String listTriggerLogs(
            @RequestParam(name = "limit", required = false, defaultValue = "50") int limit,
            @RequestParam(name = "sourceType", required = false) String sourceType) {
        JSONObject jout = new JSONObject();
        try {
            JSONArray logs = configService.getRecentTriggerLogs(limit, sourceType);
            jout.put("code", 200);
            jout.put("status", "SUCCESS");
            jout.put("data", logs);
            jout.put("total", logs.length());
        } catch (Exception e) {
            jout.put("code", 500);
            jout.put("description", "Server error: " + e.getMessage());
        }
        return jout.toString();
    }
}
