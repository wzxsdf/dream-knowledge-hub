package jsu.weizixuan.firstdream.module.relation.event;

/**
 * 关系领域事件。
 * 用于在关系变更时通过Outbox模式异步驱动粉丝表、缓存与计数的更新。
 */
public record RelationEvent(
        /** 事件类型：FollowCreated-关注创建 / FollowCanceled-关注取消 */
        String type,
        /** 触发方用户ID（关注者） */
        Long fromUserId,
        /** 目标方用户ID（被关注者） */
        Long toUserId,
        /** 关系记录ID，用于幂等去重，取消关注时为空 */
        Long id) {
}
