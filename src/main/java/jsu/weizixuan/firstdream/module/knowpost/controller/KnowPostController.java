package jsu.weizixuan.firstdream.module.knowpost.controller;


import jakarta.validation.Valid;
import jsu.weizixuan.firstdream.module.auth.service.JwtService;
import jsu.weizixuan.firstdream.module.knowpost.pojo.request.KnowPostContentConfirmRequest;
import jsu.weizixuan.firstdream.module.knowpost.pojo.request.KnowPostPatchRequest;
import jsu.weizixuan.firstdream.module.knowpost.pojo.request.KnowPostTopPatchRequest;
import jsu.weizixuan.firstdream.module.knowpost.pojo.request.KnowPostVisibilityPatchRequest;
import jsu.weizixuan.firstdream.module.knowpost.pojo.vo.FeedPageResponse;
import jsu.weizixuan.firstdream.module.knowpost.pojo.vo.KnowPostDetailResponse;
import jsu.weizixuan.firstdream.module.knowpost.pojo.vo.KnowPostDraftCreateResponse;
import jsu.weizixuan.firstdream.module.knowpost.service.KnowPostFeedService;
import jsu.weizixuan.firstdream.module.knowpost.service.KnowPostService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

/**
 * 知识帖文控制器
 * <p>提供知识帖文的完整生命周期管理API，包括：</p>
 * <ul>
 *   <li>草稿创建与管理</li>
 *   <li>内容上传与确认</li>
 *   <li>元数据编辑</li>
 *   <li>发布与权限控制</li>
 *   <li>Feed流查询</li>
 *   <li>详情查看</li>
 * </ul>
 *
 * <p><b>认证方式</b>：JWT Bearer Token</p>
 * <p><b>基础路径</b>：/api/v1/knowposts</p>
 *
 * @author FirstDream Team
 * @since 1.0.0
 */
@RestController
@RequestMapping("/api/v1/knowposts")
@Validated
@RequiredArgsConstructor
public class KnowPostController {

    private final KnowPostService service;
    private final KnowPostFeedService feedService;
    private final JwtService jwtService;

    /**
     * 创建知识帖文草稿
     * <p>使用雪花算法生成分布式ID，创建初始状态的草稿记录。</p>
     * <p>默认配置：</p>
     * <ul>
     *   <li>类型：image_text</li>
     *   <li>可见性：public</li>
     *   <li>置顶：false</li>
     * </ul>
     *
     * @param jwt JWT认证令牌，从请求头自动注入
     * @return 包含新建草稿ID的响应对象
     */
    @PostMapping("/drafts")
    public KnowPostDraftCreateResponse createDraft(@AuthenticationPrincipal Jwt jwt) {
        long userId = jwtService.extractUserId(jwt);
        long id = service.createDraft(userId);
        return new KnowPostDraftCreateResponse(String.valueOf(id));
    }

    /**
     * 确认内容上传
     * <p>客户端完成文件上传到OSS后，调用此接口确认并写入元信息。</p>
     *
     * @param id 知识帖文ID（路径参数）
     * @param request 包含OSS对象信息的请求体（objectKey/etag/size/sha256）
     * @param jwt JWT认证令牌，从请求头自动注入
     * @return HTTP 204 No Content，表示更新成功
     */
    @PostMapping("/{id}/content/confirm")
    public ResponseEntity<Void> confirmContent(@PathVariable("id") long id,
                                               @Valid @RequestBody KnowPostContentConfirmRequest request,
                                               @AuthenticationPrincipal Jwt jwt) {
        long userId = jwtService.extractUserId(jwt);
        service.confirmContent(userId, id, request.objectKey(), request.etag(), request.size(), request.sha256());
        return ResponseEntity.noContent().build();
    }

    /**
     * 更新知识帖文元数据
     * <p>支持部分更新，只修改请求体中包含的字段。</p>
     * <p>可更新字段：</p>
     * <ul>
     *   <li>title - 标题</li>
     *   <li>description - 摘要</li>
     *   <li>tagId - 分类标签ID</li>
     *   <li>tags - 标签数组</li>
     *   <li>imgUrls - 图片URL数组</li>
     *   <li>visible - 可见性</li>
     *   <li>isTop - 是否置顶</li>
     * </ul>
     *
     * @param id 知识帖文ID（路径参数）
     * @param request 包含待更新字段的请求体
     * @param jwt JWT认证令牌，从请求头自动注入
     * @return HTTP 204 No Content，表示更新成功
     */
    @PatchMapping("/{id}")
    public ResponseEntity<Void> patchMetadata(@PathVariable("id") long id,
                                              @Valid @RequestBody KnowPostPatchRequest request,
                                              @AuthenticationPrincipal Jwt jwt) {
        long userId = jwtService.extractUserId(jwt);
        service.updateMetadata(userId, id, request.title(), request.tagId(), request.tags(), request.imgUrls(), request.visible(), request.isTop(), request.description());
        return ResponseEntity.noContent().build();
    }

    /**
     * 发布知识帖文
     * <p>将草稿状态变更为已发布，执行以下操作：</p>
     * <ul>
     *   <li>更新状态为published</li>
     *   <li>记录发布时间</li>
     *   <li>增加用户发布计数</li>
     *   <li>触发RAG预索引</li>
     * </ul>
     *
     * @param id 知识帖文ID（路径参数）
     * @param jwt JWT认证令牌，从请求头自动注入
     * @return HTTP 204 No Content，表示发布成功
     */
    @PostMapping("/{id}/publish")
    public ResponseEntity<Void> publish(@PathVariable("id") long id,
                                        @AuthenticationPrincipal Jwt jwt) {
        long userId = jwtService.extractUserId(jwt);
        service.publish(userId, id);
        return ResponseEntity.noContent().build();
    }

    /**
     * 设置置顶状态
     * <p>置顶的内容会在个人发布列表中优先展示。</p>
     *
     * @param id 知识帖文ID（路径参数）
     * @param request 包含置顶状态的请求体
     * @param jwt JWT认证令牌，从请求头自动注入
     * @return HTTP 204 No Content，表示更新成功
     */
    @PatchMapping("/{id}/top")
    public ResponseEntity<Void> patchTop(@PathVariable("id") long id,
                                         @Valid @RequestBody KnowPostTopPatchRequest request,
                                         @AuthenticationPrincipal Jwt jwt) {
        long userId = jwtService.extractUserId(jwt);
        service.updateTop(userId, id, request.isTop());
        return ResponseEntity.noContent().build();
    }

    /**
     * 设置可见性
     * <p>控制内容谁能看到，支持以下级别：</p>
     * <ul>
     *   <li>public - 完全公开</li>
     *   <li>followers - 仅粉丝</li>
     *   <li>school - 同校</li>
     *   <li>private - 仅自己</li>
     *   <li>unlisted - 不列出</li>
     * </ul>
     *
     * @param id 知识帖文ID（路径参数）
     * @param request 包含可见性级别的请求体
     * @param jwt JWT认证令牌，从请求头自动注入
     * @return HTTP 204 No Content，表示更新成功
     */
    @PatchMapping("/{id}/visibility")
    public ResponseEntity<Void> patchVisibility(@PathVariable("id") long id,
                                                @Valid @RequestBody KnowPostVisibilityPatchRequest request,
                                                @AuthenticationPrincipal Jwt jwt) {
        long userId = jwtService.extractUserId(jwt);
        service.updateVisibility(userId, id, request.visible());
        return ResponseEntity.noContent().build();
    }

    /**
     * 删除知识帖文（软删除）
     * <p>并非真正删除数据，而是将状态标记为deleted。</p>
     * <p>软删除后：</p>
     * <ul>
     *   <li>所有查询自动过滤</li>
     *   <li>数据仍可恢复</li>
     *   <li>保留审计记录</li>
     * </ul>
     *
     * @param id 知识帖文ID（路径参数）
     * @param jwt JWT认证令牌，从请求头自动注入
     * @return HTTP 204 No Content，表示删除成功
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable("id") long id,
                                       @AuthenticationPrincipal Jwt jwt) {
        long userId = jwtService.extractUserId(jwt);
        service.delete(userId, id);
        return ResponseEntity.noContent().build();
    }

    /**
     * 获取首页Feed流
     * <p>查询公开且已发布的知识帖文列表，按发布时间倒序排列。</p>
     * <p>特性：</p>
     * <ul>
     *   <li>支持匿名访问（jwt可为null）</li>
     *   <li>使用三级缓存优化性能</li>
     *   <li>返回用户个性化状态（liked/faved）</li>
     * </ul>
     *
     * @param page 页码，从1开始，默认为1
     * @param size 每页数量，默认20，最大50
     * @param jwt JWT认证令牌（可选），用于获取用户个性化状态
     * @return 包含Feed列表和分页信息的响应对象
     */
    @GetMapping("/feed")
    public FeedPageResponse feed(@RequestParam(value = "page", defaultValue = "1") int page,
                                 @RequestParam(value = "size", defaultValue = "20") int size,
                                 @AuthenticationPrincipal Jwt jwt) {
        Long userId = (jwt == null) ? null : jwtService.extractUserId(jwt);
        return feedService.getPublicFeed(page, size, userId);
    }

    /**
     * 获取"我的发布"列表
     * <p>查询当前用户已发布的知识帖文，按置顶和发布时间排序。</p>
     * <p>特性：</p>
     * <ul>
     *   <li>需要登录认证</li>
     *   <li>返回isTop字段</li>
     *   <li>按is_top DESC, publish_time DESC排序</li>
     * </ul>
     *
     * @param page 页码，从1开始，默认为1
     * @param size 每页数量，默认20，最大50
     * @param jwt JWT认证令牌，从请求头自动注入
     * @return 包含个人发布列表和分页信息的响应对象
     */
    @GetMapping("/mine")
    public FeedPageResponse mine(@RequestParam(value = "page", defaultValue = "1") int page,
                                 @RequestParam(value = "size", defaultValue = "20") int size,
                                 @AuthenticationPrincipal Jwt jwt) {
        long userId = jwtService.extractUserId(jwt);
        return feedService.getMyPublished(userId, page, size);
    }

    /**
     * 获取知识帖文详情
     * <p>访问控制：</p>
     * <ul>
     *   <li>公开内容（published + public）：匿名可访问</li>
     *   <li>其他内容：仅作者可访问</li>
     *   <li>软删除内容：不可见</li>
     * </ul>
     * <p>返回数据包含：</p>
     * <ul>
     *   <li>基础信息（标题、内容、标签等）</li>
     *   <li>作者信息（昵称、头像、认证信息）</li>
     *   <li>统计数据（点赞、收藏数）</li>
     *   <li>用户状态（是否已点赞/收藏）</li>
     * </ul>
     *
     * @param id 知识帖文ID（路径参数）
     * @param jwt JWT认证令牌（可选），匿名访问时为null
     * @return 知识帖文详情响应对象
     */
    @GetMapping("/detail/{id}")
    public KnowPostDetailResponse detail(@PathVariable("id") long id,
                                         @AuthenticationPrincipal Jwt jwt) {
        Long userId = (jwt == null) ? null : jwtService.extractUserId(jwt);
        return service.getDetail(id, userId);
    }
}