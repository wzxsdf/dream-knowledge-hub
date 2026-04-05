package jsu.weizixuan.firstdream.module.knowpost.pojo.entity;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.time.Instant;

/**
 * 知识帖文详情查询结果行映射
 * <p>用于Mapper查询结果映射，包含知识帖文详情和作者信息。</p>
 * <p>对应SQL查询：know_posts JOIN users</p>
 *
 * <p><b>特点</b>：</p>
 * <ul>
 *   <li>包含完整的作者信息（头像、昵称、标签）</li>
 *   <li>包含内容URL和校验信息</li>
 *   <li>Tags和ImgUrls字段为JSON字符串，需解析使用</li>
 * </ul>
 *
 * @author FirstDream Team
 * @since 1.0.0
 */
@Data
@Schema(description = "知识帖文详情查询结果")
public class KnowPostDetailRow {

    @Schema(description = "知识帖文ID", example = "1234567890")
    private Long id;

    @Schema(description = "创建者用户ID", example = "1001")
    private Long creatorId;

    @Schema(description = "标题", example = "Java并发编程实战")
    private String title;

    @Schema(description = "摘要描述", example = "深入理解Java并发编程的核心概念")
    private String description;

    @Schema(description = "标签数组（JSON格式）", example = "[\"Java\",\"并发\"]")
    private String tags;

    @Schema(description = "图片URL数组（JSON格式）", example = "[\"https://cdn.example.com/cover.jpg\"]")
    private String imgUrls;

    @Schema(description = "内容URL", example = "https://cdn.example.com/posts/123/content.pdf")
    private String contentUrl;

    @Schema(description = "OSS ETag", example = "abc123def456")
    private String contentEtag;

    @Schema(description = "内容SHA256校验和", example = "a1b2c3d4...")
    private String contentSha256;

    @Schema(description = "作者头像URL", example = "https://cdn.example.com/avatar/1001.jpg")
    private String authorAvatar;

    @Schema(description = "作者昵称", example = "张三")
    private String authorNickname;

    @Schema(description = "作者领域标签（JSON格式）", example = "{\"level\":\"高级\",\"cert\":true}")
    private String authorTagJson;

    @Schema(description = "发布时间", example = "2026-03-21T12:00:00Z")
    private Instant publishTime;

    @Schema(description = "是否置顶", example = "false")
    private Boolean isTop;

    @Schema(description = "可见性级别", example = "public")
    private String visible;

    @Schema(description = "内容类型", example = "image_text")
    private String type;

    @Schema(description = "状态", example = "published")
    private String status;
}