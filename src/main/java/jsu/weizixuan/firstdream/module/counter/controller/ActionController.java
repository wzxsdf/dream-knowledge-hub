package jsu.weizixuan.firstdream.module.counter.controller;


import jakarta.validation.Valid;
import jsu.weizixuan.firstdream.module.counter.pojo.ActionRequest;
import jsu.weizixuan.firstdream.module.counter.service.CounterService;
import jsu.weizixuan.firstdream.module.auth.service.JwtService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 行为接口：点赞/取消点赞、收藏/取消收藏。
 *
 * <p>所有接口基于登录用户，返回操作是否改变状态以及当前状态值。</p>
 */
@RestController
@RequestMapping("/api/v1/action")
public class ActionController {

    private final CounterService counterService;
    private final JwtService jwtService;

    public ActionController(CounterService counterService, JwtService jwtService) {
        this.counterService = counterService;
        this.jwtService = jwtService;
    }

    /**
     * 点赞操作接口。
     *
     * <p>功能描述：</p>
     * <ul>
     *   <li>对指定实体进行点赞操作</li>
     *   <li>支持所有实体类型（knowpost、article等）</li>
     *   <li>幂等性保证：重复点赞不会产生错误</li>
     * </ul>
     *
     * <p>请求示例：</p>
     * <pre>
     * POST /api/v1/action/like
     * {
     *   "entityType": "knowpost",
     *   "entityId": "12345"
     * }
     * </pre>
     *
     * <p>响应示例：</p>
     * <pre>
     * {
     *   "changed": true,   // true表示点赞成功，false表示已点赞
     *   "liked": true      // 当前点赞状态
     * }
     * </pre>
     *
     * <p>响应字段说明：</p>
     * <ul>
     *   <li>changed: 是否改变状态（避免前端重复提示）</li>
     *   <li>liked: 当前点赞状态（用于UI展示）</li>
     * </ul>
     *
     * @param req 行为请求（包含entityType和entityId）
     * @param jwt JWT认证令牌（从中提取用户ID）
     * @return 包含changed和liked字段的响应
     */
    @PostMapping("/like")
    public ResponseEntity<Map<String, Object>> like(@Valid @RequestBody ActionRequest req,
                                                    @AuthenticationPrincipal Jwt jwt) {
        long uid = jwtService.extractUserId(jwt);
        boolean changed = counterService.like(req.getEntityType(), req.getEntityId(), uid);
        return ResponseEntity.ok(Map.of(
                "changed", changed, // 标识这次操作是否改变状态（避免重复点击）
                "liked", counterService.isLiked(req.getEntityType(), req.getEntityId(), uid)
        ));
    }

    /**
     * 取消点赞操作接口。
     *
     * <p>功能描述：</p>
     * <ul>
     *   <li>取消对指定实体的点赞</li>
     *   <li>幂等性保证：重复取消不会产生错误</li>
     * </ul>
     *
     * <p>响应示例：</p>
     * <pre>
     * {
     *   "changed": true,   // true表示取消成功，false表示未点赞
     *   "liked": false     // 当前点赞状态
     * }
     * </pre>
     *
     * @param req 行为请求（包含entityType和entityId）
     * @param jwt JWT认证令牌
     * @return 包含changed和liked字段的响应
     */
    @PostMapping("/unlike")
    public ResponseEntity<Map<String, Object>> unlike(@Valid @RequestBody ActionRequest req,
                                                      @AuthenticationPrincipal Jwt jwt) {
        long uid = jwtService.extractUserId(jwt);
        boolean changed = counterService.unlike(req.getEntityType(), req.getEntityId(), uid);
        return ResponseEntity.ok(Map.of(
                "changed", changed, // 状态是否发生变化
                "liked", counterService.isLiked(req.getEntityType(), req.getEntityId(), uid)
        ));
    }

    /**
     * 收藏操作接口。
     *
     * <p>功能描述：</p>
     * <ul>
     *   <li>对指定实体进行收藏操作</li>
     *   <li>幂等性保证：重复收藏不会产生错误</li>
     * </ul>
     *
     * <p>响应示例：</p>
     * <pre>
     * {
     *   "changed": true,   // true表示收藏成功，false表示已收藏
     *   "faved": true      // 当前收藏状态
     * }
     * </pre>
     *
     * @param req 行为请求（包含entityType和entityId）
     * @param jwt JWT认证令牌
     * @return 包含changed和faved字段的响应
     */
    @PostMapping("/fav")
    public ResponseEntity<Map<String, Object>> fav(@Valid @RequestBody ActionRequest req,
                                                   @AuthenticationPrincipal Jwt jwt) {
        long uid = jwtService.extractUserId(jwt);
        boolean changed = counterService.fav(req.getEntityType(), req.getEntityId(), uid);
        return ResponseEntity.ok(Map.of(
                "changed", changed, // 状态是否发生变化
                "faved", counterService.isFaved(req.getEntityType(), req.getEntityId(), uid)
        ));
    }

    /**
     * 取消收藏操作接口。
     *
     * <p>功能描述：</p>
     * <ul>
     *   <li>取消对指定实体的收藏</li>
     *   <li>幂等性保证：重复取消不会产生错误</li>
     * </ul>
     *
     * <p>响应示例：</p>
     * <pre>
     * {
     *   "changed": true,   // true表示取消成功，false表示未收藏
     *   "faved": false     // 当前收藏状态
     * }
     * </pre>
     *
     * @param req 行为请求（包含entityType和entityId）
     * @param jwt JWT认证令牌
     * @return 包含changed和faved字段的响应
     */
    @PostMapping("/unfav")
    public ResponseEntity<Map<String, Object>> unfav(@Valid @RequestBody ActionRequest req,
                                                     @AuthenticationPrincipal Jwt jwt) {
        long uid = jwtService.extractUserId(jwt);
        boolean changed = counterService.unfav(req.getEntityType(), req.getEntityId(), uid);
        return ResponseEntity.ok(Map.of(
                "changed", changed, // 状态是否发生变化
                "faved", counterService.isFaved(req.getEntityType(), req.getEntityId(), uid)
        ));
    }
}