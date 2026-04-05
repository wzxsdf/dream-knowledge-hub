package jsu.weizixuan.firstdream.module.knowpost.pojo.entity;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * 知识帖文实体类
 * <p>对应数据库表 know_posts，表示知识帖文的完整信息。</p>
 *
 * <p><b>状态流转</b>：draft → published → deleted</p>
 * <p><b>可见性级别</b>：public / followers / school / private / unlisted</p>
 * <p><b>内容类型</b>：image_text / video / markdown</p>
 *
 * @author FirstDream Team
 * @since 1.0.0
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "知识帖文实体")
public class KnowPost {

    @Schema(description = "知识帖文ID（雪花算法生成）", example = "1234567890")
    private Long id;

    @Schema(description = "分类标签ID", example = "10")
    private Long tagId;

    @Schema(description = "标签数组（JSON格式）", example = "[\"Java\",\"并发编程\",\"多线程\"]")
    private String tags;

    @Schema(description = "标题", example = "Java并发编程实战", requiredMode = Schema.RequiredMode.REQUIRED, maxLength = 200)
    @NotBlank(message = "标题不能为空")
    @Size(max = 200, message = "标题长度不能超过200字符")
    private String title;

    @Schema(description = "摘要描述", example = "深入理解Java并发编程的核心概念", maxLength = 500)
    @Size(max = 500, message = "摘要长度不能超过500字符")
    private String description;

    @Schema(description = "内容URL（对象存储公共访问地址）", example = "https://cdn.example.com/posts/123/content.pdf")
    private String contentUrl;

    @Schema(description = "OSS对象存储键", example = "posts/123/original.pdf")
    private String contentObjectKey;

    @Schema(description = "OSS ETag（用于验证文件完整性）", example = "abc123def456")
    private String contentEtag;

    @Schema(description = "内容大小（字节）", example = "1024000")
    private Long contentSize;

    @Schema(description = "内容SHA256校验和", example = "a1b2c3d4e5f6...")
    private String contentSha256;

    @Schema(description = "创建者用户ID", example = "1001", requiredMode = Schema.RequiredMode.REQUIRED)
    private Long creatorId;

    @Schema(description = "是否置顶", example = "false")
    private Boolean isTop;

    @Schema(description = "内容类型", example = "image_text", allowableValues = {"image_text", "video", "markdown"})
    private String type;

    @Schema(description = "可见性级别", example = "public",
            allowableValues = {"public", "followers", "school", "private", "unlisted"},
            requiredMode = Schema.RequiredMode.REQUIRED)
    @Pattern(regexp = "^(public|followers|school|private|unlisted)$", message = "可见性参数非法")
    private String visible;

    @Schema(description = "图片URL数组（JSON格式）", example = "[\"https://cdn.example.com/img1.jpg\",\"https://cdn.example.com/img2.jpg\"]")
    private String imgUrls;

    @Schema(description = "视频URL", example = "https://cdn.example.com/video.mp4")
    private String videoUrl;

    @Schema(description = "状态", example = "published",
            allowableValues = {"draft", "published", "deleted"},
            requiredMode = Schema.RequiredMode.REQUIRED)
    @Pattern(regexp = "^(draft|published|deleted)$", message = "状态参数非法")
    private String status;

    @Schema(description = "创建时间", example = "2026-03-21T10:30:00Z")
    private Instant createTime;

    @Schema(description = "更新时间", example = "2026-03-21T11:30:00Z")
    private Instant updateTime;

    @Schema(description = "发布时间", example = "2026-03-21T12:00:00Z")
    private Instant publishTime;
}