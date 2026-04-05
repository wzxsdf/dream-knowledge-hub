package jsu.weizixuan.firstdream.module.counter.controller;


import jsu.weizixuan.firstdream.module.counter.pojo.CountsResponse;
import jsu.weizixuan.firstdream.module.counter.schema.CounterSchema;
import jsu.weizixuan.firstdream.module.counter.service.CounterService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * 计数读取接口：返回指定实体在给定指标上的汇总计数（SDS）。
 */
@RestController
@RequestMapping("/api/v1/counter")
public class CounterController {

    private final CounterService counterService;

    public CounterController(CounterService counterService) {
        this.counterService = counterService;
    }

    /**
     * 获取实体的计数汇总。
     *
     * <p>功能描述：</p>
     * <ul>
     *   <li>查询指定实体的多维度计数（点赞、收藏等）</li>
     *   <li>从SDS固定结构读取，性能优异</li>
     *   <li>支持查询全部指标或指定指标</li>
     * </ul>
     *
     * <p>请求示例：</p>
     * <pre>
     * # 查询所有指标
     * GET /api/v1/counter/knowpost/12345
     *
     * # 查询指定指标
     * GET /api/v1/counter/knowpost/12345?metrics=like,fav
     * </pre>
     *
     * <p>响应示例：</p>
     * <pre>
     * {
     *   "entityType": "knowpost",
     *   "entityId": "12345",
     *   "counts": {
     *     "like": 150,
     *     "fav": 45
     *   }
     * }
     * </pre>
     *
     * <p>支持的指标：</p>
     * <ul>
     *   <li>like: 点赞数</li>
     *   <li>fav: 收藏数</li>
     *   <li>read: 阅读数（预留）</li>
     *   <li>comment: 评论数（预留）</li>
     *   <li>repost: 转发数（预留）</li>
     * </ul>
     *
     * <p>异常处理：</p>
     * <ul>
     *   <li>未知指标：自动过滤，不影响其他指标查询</li>
     *   <li>SDS缺失：触发重建机制（可能耗时较长）</li>
     *   <li>重建失败：返回零值计数（降级策略）</li>
     * </ul>
     *
     * @param entityType 实体类型（如knowpost、article）
     * @param entityId 实体ID
     * @param metricsStr 可选，指标列表（逗号分隔），为空则返回全部支持指标
     * @return 包含实体信息和计数的响应对象
     */
    @GetMapping("/{etype}/{eid}")
    public ResponseEntity<CountsResponse> getCounts(@PathVariable("etype") String entityType,
                                                    @PathVariable("eid") String entityId,
                                                    @RequestParam(value = "metrics", required = false) String metricsStr) {
        List<String> metrics;
        if (metricsStr == null || metricsStr.isBlank()) {
            metrics = new ArrayList<>(CounterSchema.SUPPORTED_METRICS); // 未指定指标时返回全部支持的计数
        } else {
            metrics = Arrays.stream(metricsStr.split(","))
                    .map(String::trim)
                    .filter(CounterSchema.SUPPORTED_METRICS::contains) // 过滤未知指标，保证请求安全
                    .toList();
        }

        Map<String, Long> counts = counterService.getCounts(entityType, entityId, metrics);

        return ResponseEntity.ok(new CountsResponse(entityType, entityId, counts));
    }
}