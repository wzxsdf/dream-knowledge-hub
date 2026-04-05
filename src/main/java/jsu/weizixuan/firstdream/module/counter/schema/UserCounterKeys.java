package jsu.weizixuan.firstdream.module.counter.schema;

/**
 * 用户维度计数键生成工具。
 */
public final class UserCounterKeys {
    private UserCounterKeys() {}

    /**
     * 生成用户维度计数SDS的Redis键。
     *
     * <p>用户维度SDS结构（20字节）：</p>
     * <ul>
     *   <li>偏移0-3: followings（关注数）</li>
     *   <li>偏移4-7: followers（粉丝数）</li>
     *   <li>偏移8-11: posts（发文数）</li>
     *   <li>偏移12-15: likes_received（获赞数）</li>
     *   <li>偏移16-19: favs_received（获收藏数）</li>
     * </ul>
     *
     * <p>键格式：</p>
     * <pre>
     * ucnt:{userId}
     * 示例：ucnt:12345
     * </pre>
     *
     * @param userId 用户ID
     * @return 用户计数SDS键
     */
    public static String sdsKey(long userId) {
        return "ucnt:" + userId;
    }
}

