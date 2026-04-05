package jsu.weizixuan.firstdream.module.knowpost.pojo.entity;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.time.Instant;

/**
 * Feed流列表项行映射
 * <p>用于首页Feed流和个人发布列表的查询结果映射。</p>
 * <p>包含Feed流展示所需的核心信息和作者信息。</p>
 *
 * <p><b>数据来源</b>：</p>
 * <ul>
 *   <li>首页Feed：status=published AND visible=public</li>
 *   <li>个人发布：creator_id={userId} AND status=published</li>
 * </ul>
 *
 * <p><b>排序规则</b>：</p>
 * <ul>
 *   <li>首页Feed：publish_time DESC</li>
 *   <li>个人发布：is_top DESC, publish_time DESC</li>
 * </ul>
 *
 * @author FirstDream Team
 * @since 1.0.0
 */
@Data
@Schema(description = "Feed流列表项")
public class KnowPostFeedRow {

    @Schema(description = "知识帖文ID", example = "1234567890")
    private Long id;

    @Schema(description = "标题", example = "Java并发编程实战")
    private String title;

    @Schema(description = "摘要描述", example = "深入理解Java并发编程的核心概念")
    private String description;

    @Schema(description = "标签数组（JSON格式）", example = "[\"Java\",\"并发\"]")
    private String tags;

    @Schema(description = "图片URL数组（JSON格式）", example = "[\"https://cdn.example.com/cover.jpg\"]")
    private String imgUrls;

    @Schema(description = "作者头像URL", example = "https://cdn.example.com/avatar/1001.jpg")
    private String authorAvatar;

    @Schema(description = "作者昵称", example = "张三")
    private String authorNickname;

    @Schema(description = "作者领域标签（JSON格式）", example = "{\"level\":\"高级\",\"cert\":true}")
    private String authorTagJson;

    @Schema(description = "发布时间", example = "2026-03-21T12:00:00Z")
    private Instant publishTime;

    @Schema(description = "是否置顶（仅个人列表返回）", example = "true")
    private Boolean isTop;
}