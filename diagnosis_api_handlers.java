    /**
     * 获取最新诊断报告（当日）
     * GET /api/analysis/{code}/latest?style=valueContrarian
     */
    public static final class GetLatestDiagnosis implements RouteHandler {
        private final DiagnosisStoreV2 diagnosisStore;

        public GetLatestDiagnosis(@Inject DiagnosisStoreV2 diagnosisStore) {
            this.diagnosisStore = diagnosisStore;
        }

        @Override
        public void handle(HttpContext ctx) throws Exception {
            String code = Serialize.decode(pathVar(ctx, "code"));
            String style = queryParam(ctx, "style", "valueContrarian");

            Optional<Map<String, Object>> diagnosis =
                diagnosisStore.loadLatest(code, Market.CN, style);

            if (diagnosis.isEmpty()) {
                ctx.sendJson(404, Map.of(
                    "error", "未找到诊断报告",
                    "code", code,
                    "style", style
                ));
                return;
            }

            ctx.sendJson(200, diagnosis.get());
        }
    }

    /**
     * 查询历史诊断记录
     * GET /api/analysis/{code}/history?style=valueContrarian&limit=10
     */
    public static final class GetDiagnosisHistory implements RouteHandler {
        private final DiagnosisStoreV2 diagnosisStore;

        public GetDiagnosisHistory(@Inject DiagnosisStoreV2 diagnosisStore) {
            this.diagnosisStore = diagnosisStore;
        }

        @Override
        public void handle(HttpContext ctx) throws Exception {
            String code = Serialize.decode(pathVar(ctx, "code"));
            String style = queryParam(ctx, "style", "valueContrarian");
            int limit = queryParamInt(ctx, "limit", 10);

            List<Map<String, Object>> history =
                diagnosisStore.loadRecent(code, Market.CN, style, limit);

            ctx.sendJson(200, Map.of(
                "code", code,
                "style", style,
                "total", history.size(),
                "history", history
            ));
        }
    }

    /**
     * 批量查询诊断状态
     * POST /api/analysis/batch/status
     * Body: {"codes": ["600519", "000858"], "style": "valueContrarian"}
     */
    public static final class BatchDiagnosisStatus implements RouteHandler {
        private final DiagnosisStoreV2 diagnosisStore;

        public BatchDiagnosisStatus(@Inject DiagnosisStoreV2 diagnosisStore) {
            this.diagnosisStore = diagnosisStore;
        }

        @Override
        public void handle(HttpContext ctx) throws Exception {
            var body = ctx.bodyAsJson();
            List<String> codes = body.getArray("codes", String.class);
            String style = body.getString("style", "valueContrarian");

            Map<String, Boolean> status = new LinkedHashMap<>();
            for (String code : codes) {
                boolean exists = diagnosisStore.existsToday(code, Market.CN, style);
                status.put(code, exists);
            }

            ctx.sendJson(200, Map.of(
                "style", style,
                "status", status
            ));
        }
    }
